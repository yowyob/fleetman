"""Essai : permis de conduire et effets des incidents (port 8081, connexion réelle de manager.dupont ; jeton factice en repli).

1. Permis : un chauffeur dont le permis ne couvre que B est refusé sur un camion (DRV_011),
   puis accepté une fois la catégorie C ajoutée.
2. Incident grave pendant un trajet : véhicule immobilisé (MAINTENANCE), trajet interrompu,
   remise en service manuelle refusée (VHC_012), véhicule de remplacement → trajet repris,
   résolution de l'incident → véhicule d'origine de nouveau disponible.

Lancer le backend avec SPRING_PROFILES_ACTIVE=local,demo,fake-auth. Le script remet les
données dans leur état initial à la fin (via psql dans le conteneur fleet-management-db).
"""
import datetime
import json
import subprocess
import urllib.error
import urllib.request

B = "http://localhost:8081"
def _manager_token():
    """Real login of manager.dupont (DEMO_PASSWORD from .env); falls back to the fake-auth token."""
    import os, time
    env = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".env")
    pw = next((l.split("=", 1)[1].strip() for l in open(env, encoding="utf-8") if l.startswith("DEMO_PASSWORD=")), None)
    for _ in range(4):
        req = urllib.request.Request(B + "/api/v1/auth/login", method="POST", headers={"Content-Type": "application/json"},
                                     data=json.dumps({"identifier": "manager.dupont", "password": pw}).encode())
        try:
            with urllib.request.urlopen(req, timeout=60) as r:
                d = json.loads(r.read())
                return (d.get("data") or d)["accessToken"]
        except urllib.error.HTTPError as e:
            if e.code < 500:
                break
            time.sleep(5)
    return "fake-token-manager1@fleetman.cm"


H = {"Authorization": "Bearer " + _manager_token(), "Content-Type": "application/json"}


def call(method, path, body=None):
    req = urllib.request.Request(B + path, method=method, headers=H,
                                 data=json.dumps(body).encode() if body is not None else None)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read()
            data = json.loads(raw) if raw else None
            return r.status, (data.get("data", data) if isinstance(data, dict) else data)
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def sql(query):
    out = subprocess.run(["docker", "exec", "fleet-management-db", "sh", "-c",
                          f'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Atc "{query}"'],
                         capture_output=True, text=True, check=True)
    return out.stdout.strip()


def items(x):
    return x.get("content", x) if isinstance(x, dict) else x


def check(label, condition, detail=""):
    print(f"  {'✅' if condition else '❌'} {label} {detail}")
    return condition


_, fleets = call("GET", "/api/v1/fleets")
fleet_ids = {f["id"] for f in items(fleets)}
_, vehicles = call("GET", "/api/v1/vehicles")
_, drivers = call("GET", "/api/v1/drivers")
vehicles = [v for v in items(vehicles) if v.get("fleetId") in fleet_ids and v.get("status") == "AVAILABLE"]
drivers = items(drivers)
type_by_vehicle = dict(line.split("|") for line in sql(
    "select v.id, coalesce(vt.code,'') from fleet.vehicles v left join fleet.vehicle_types vt "
    "on vt.id = v.vehicle_type_id").splitlines())

# A truck with no shift or trip today: step 2 plans a trip "now", which a demo shift of another
# driver on the same truck would rightly refuse (TRP_013) during working hours.
busy_today = set(sql(
    "select vehicle_id from fleet.assignments where start_datetime::date = current_date "
    "and status not in ('CANCELLED','COMPLETED') union "
    "select vehicle_id from fleet.trips where deleted_at is null and start_date = current_date "
    "and status not in ('CANCELLED','COMPLETED','MISSED')").split())
trucks = [v for v in vehicles if type_by_vehicle.get(v["id"]) == "TRUCK"]
truck = next((v for v in trucks if v["id"] not in busy_today), trucks[0])
busy_drivers = set(sql(
    "select driver_id from fleet.assignments where start_datetime::date = current_date "
    "and status not in ('CANCELLED','COMPLETED') union "
    "select driver_id from fleet.trips where deleted_at is null and start_date = current_date "
    "and status not in ('CANCELLED','COMPLETED','MISSED')").split())
fleet_drivers = [d for d in drivers if d.get("fleetId") == truck["fleetId"]]
driver = next((d for d in fleet_drivers if (d.get("userId") or d.get("id")) not in busy_drivers), fleet_drivers[0])
driver_id = driver.get("userId") or driver.get("id")
other_vehicle = next(v for v in vehicles if v["fleetId"] == truck["fleetId"] and v["id"] != truck["id"])
day = (datetime.date.today() + datetime.timedelta(days=5)).isoformat()
created_trips = []
# Trips are removed by SQL at the end (never closed), so the driver/vehicle link a departure sets is restored by hand.
saved_link = sql(f"select coalesce(assigned_vehicle_id::text, '') from fleet.drivers where user_id='{driver_id}'")
saved_current = {v: sql(f"select coalesce(current_driver_id::text, '') from fleet.vehicles where id='{v}'")
                 for v in (truck["id"], other_vehicle["id"])}
notif_mark = sql("select coalesce(max(created_at), 'epoch') from fleet.notifications")
# Les entreprises démarrent sur l'offre gratuite (migration 056), sans déclaration d'incident :
# plan Pro le temps de l'essai, restauré à la fin.
COMPANY = sql(f"select company_id from fleet.fleets where id='{truck['fleetId']}'")
saved_plan = sql(f"select plan_id||'|'||subscription_status from fleet.companies where id='{COMPANY}'")
parked_licence = ""
try:
    sql(f"update fleet.companies set plan_id=(select id from fleet.subscription_plans where name='Pro' and is_active), "
        f"subscription_status='ACTIVE' where id='{COMPANY}'")
    # One current licence per driver (uq_documents_current): the driver's own licence is set aside during the test
    # and restored in finally.
    parked_licence = sql(f"select coalesce(string_agg(id::text, ','), '') from fleet.documents where target_type='DRIVER' "
                         f"and target_id='{driver_id}' and doc_type='DRIVING_LICENSE' and is_current")
    if parked_licence:
        sql("update fleet.documents set is_current=false where id in (" + ",".join(repr(x) for x in parked_licence.split(",")) + ")")
    sql(f"insert into fleet.documents (id, target_type, target_id, doc_type, doc_number, license_categories, expiry_date, file_url, "
        f"review_status, is_current, created_at, updated_at) values (gen_random_uuid(), 'DRIVER', '{driver_id}', 'DRIVING_LICENSE', "
        f"'TEST-INC-LIC', 'B', current_date + 400, '/api/v1/files/test-inc.pdf', 'APPROVED', TRUE, now(), now())")

    # Depuis la migration 055, un véhicule doit être en règle (assurance, visite technique,
    # carte grise) pour partir : pièces de test temporaires, supprimées à la fin.
    for vid in {truck["id"], other_vehicle["id"]}:
        parked_vehicle = sql(f"select coalesce(string_agg(id::text, ','), '') from fleet.documents where target_type='VEHICLE' "
                             f"and target_id='{vid}' and doc_type in ('INSURANCE','TECHNICAL_CONTROL','REGISTRATION') and is_current")
        if parked_vehicle:
            sql("update fleet.documents set is_current=false where id in (" + ",".join(repr(x) for x in parked_vehicle.split(",")) + ")")
            parked_licence = ",".join(x for x in (parked_licence, parked_vehicle) if x)
        for doc in ("INSURANCE", "TECHNICAL_CONTROL", "REGISTRATION"):
            sql(f"insert into fleet.documents (id, target_type, target_id, doc_type, doc_number, expiry_date, file_url, review_status, "
                f"is_current, created_at, updated_at) values (gen_random_uuid(), 'VEHICLE', '{vid}', '{doc}', 'TEST-INC-{doc}', "
                f"current_date + 400, '/api/v1/files/test-inc.pdf', 'APPROVED', TRUE, now(), now())")

    print("1. Permis de conduire")
    sql(f"update fleet.documents set license_categories='B' "
        f"where target_id='{driver_id}' and doc_type='DRIVING_LICENSE' and doc_number='TEST-INC-LIC'")
    body = {"vehicleId": truck["id"], "driverId": driver_id, "startDate": day, "startTime": "08:00:00",
            "scheduledReturnDatetime": f"{day}T12:00:00", "departureKmIndex": 1000, "departureFuelIndex": 30, "destinationLocation": "Essai"}
    s, r = call("POST", "/api/v1/trips", body)
    check("permis B seul sur un camion → refusé", s == 422 and r.get("code") == "DRV_011", f"({s} {r.get('code')})")
    sql(f"update fleet.documents set license_categories='B,C' "
        f"where target_id='{driver_id}' and doc_type='DRIVING_LICENSE' and doc_number='TEST-INC-LIC'")
    s, r = call("POST", "/api/v1/trips", body)
    if check("permis B,C sur un camion → accepté", s in (200, 201), f"({s})"):
        created_trips.append(r["id"])

    print("2. Incident grave pendant un trajet")
    now = datetime.datetime.now()
    s, trip = call("POST", "/api/v1/trips", {
        "vehicleId": truck["id"], "driverId": driver_id,
        "startDate": now.date().isoformat(), "startTime": now.strftime("%H:%M:%S"),
        "scheduledReturnDatetime": (now + datetime.timedelta(hours=3)).strftime("%Y-%m-%dT%H:%M:%S"),
        "departureKmIndex": 1000, "departureFuelIndex": 30, "destinationLocation": "Essai"})
    check("trajet créé", s in (200, 201), f"({s} {trip.get('code') if s >= 400 else ''})")
    created_trips.append(trip["id"])
    s, trip = call("POST", f"/api/v1/trips/{trip['id']}/start")
    check("départ enregistré", s == 200 and trip.get("status") == "DEPARTED", f"({s})")

    s, incident = call("POST", "/api/v1/operations/incidents", {
        "type": "ACCIDENT", "severity": "CRITICAL", "description": "Essai automatisé",
        "vehicleId": truck["id"], "driverId": driver_id, "cost": 0})
    if s in (200, 201):
        _, c = call("GET", f"/api/v1/operations/incidents/{incident['id']}/case")
        check("trajet en cours rattaché au dossier", c.get("tripCode") == trip.get("tripCode"), f"({c.get('tripCode')})")
    check("incident CRITICAL déclaré", s in (200, 201), f"({s} {incident.get('code') or ''} {incident.get('message') or ''})")
    status = sql(f"select status from fleet.vehicles where id='{truck['id']}'")
    check("véhicule immobilisé", status == "MAINTENANCE", f"({status})")
    _, t = call("GET", f"/api/v1/trips/{trip['id']}")
    check("trajet interrompu, toujours ouvert", t.get("interrupted") and t.get("status") == "DEPARTED",
          f"(interrupted={t.get('interrupted')}, status={t.get('status')})")

    s, r = call("PATCH", f"/api/v1/vehicles/{truck['id']}", {"status": "AVAILABLE"})
    check("remise en service manuelle refusée", s == 409 and r.get("code") == "VHC_012", f"({s} {r.get('code')})")

    sql(f"update fleet.documents set license_categories='B,C,D' "
        f"where target_id='{driver_id}' and doc_type='DRIVING_LICENSE' and doc_number='TEST-INC-LIC'")
    s, t = call("PATCH", f"/api/v1/trips/{trip['id']}/vehicle", {"newVehicleId": other_vehicle["id"]})
    check("véhicule de remplacement → mission reprise", s == 200 and not t.get("interrupted")
          and t.get("resumedAt"), f"({s} {t.get('code') if s >= 400 else ''})")

    for step in ("ACKNOWLEDGED", "UNDER_INVESTIGATION", "RESOLVED"):
        s, r = call("POST", f"/api/v1/operations/incidents/{incident['id']}/transition", {"status": step})
    check("incident résolu", s == 200, f"({s})")
    status = sql(f"select status from fleet.vehicles where id='{truck['id']}'")
    check("véhicule d'origine de nouveau disponible", status == "AVAILABLE", f"({status})")
finally:
    sql(f"update fleet.drivers set assigned_vehicle_id={repr(saved_link) if saved_link else 'NULL'} where user_id='{driver_id}'")
    for vid_, cur in saved_current.items():
        sql(f"update fleet.vehicles set current_driver_id={repr(cur) if cur else 'NULL'} where id='{vid_}'")
    sql(f"delete from fleet.notifications where created_at > '{notif_mark}' and user_id='{driver_id}'")
    sql("delete from fleet.documents where doc_number like 'TEST-INC-%'")
    if parked_licence:
        sql("update fleet.documents set is_current=true where id in (" + ",".join(repr(x) for x in parked_licence.split(",")) + ")")
    # Remise en état : trajets, incident d'essai, dépenses auto, permis et statuts.
    for trip_id in created_trips:
        sql(f"delete from fleet.trips where id='{trip_id}'")
    sql("delete from fleet.expenses where source_id in "
        "(select id from fleet.incidents where description='Essai automatisé')")
    sql("delete from fleet.notifications where title like 'Suivi d%' and data like '%INCIDENT%' and exists "
        "(select 1 from fleet.incidents i where i.description='Essai automatisé' and fleet.notifications.data like '%' || i.id || '%')")
    sql("delete from fleet.alert_events where source_entity_id in (select id from fleet.incidents where description='Essai automatisé')")
    sql("delete from fleet.incidents where description='Essai automatisé'")
    sql(f"update fleet.vehicles set status='AVAILABLE' where id in ('{truck['id']}','{other_vehicle['id']}')")
    plan_id, plan_status = saved_plan.split("|")
    sql(f"update fleet.companies set plan_id='{plan_id}', subscription_status='{plan_status}' where id='{COMPANY}'")
    print("  ↺ données d'essai supprimées")
