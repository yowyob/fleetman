#!/usr/bin/env python3
"""Simule les positions GPS d'un chauffeur pendant son trajet en cours, pour tester le géofencing
sans téléphone (en temps normal, c'est l'application mobile qui les envoie).

Prérequis : un trajet démarré (statut DEPARTED) dont le chauffeur est celui passé en argument.
Le mot de passe est lu dans DEMO_PASSWORD du fichier .env du backend ; il n'est jamais affiché.

Exemples :
  python3 scripts/simulate_geofence_trip.py driver.meke
  python3 scripts/simulate_geofence_trip.py driver.meke --points "4.07,9.66,30;4.10,9.62,40"

Le parcours par défaut traverse les zones de démonstration de « Flotte Douala » :
départ dans « Dépôt Bonabéri » puis sortie (alerte de sortie), entrée dans « Port de Douala » à
95 km/h (zone interdite + excès de vitesse), sortie, puis entrée dans « Zone Bassa » (zone interdite).
"""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request

API = os.environ.get("FLEETMAN_API", "http://localhost:8081/api/v1")
ENV_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".env")

# (latitude, longitude, vitesse km/h, commentaire)
DEFAULT_ROUTE = [
    (4.0700, 9.6600, 25, "dans Dépôt Bonabéri"),
    (4.0880, 9.6400, 45, "hors de Dépôt Bonabéri : alerte de sortie attendue"),
    (4.0600, 9.6900, 50, "en route, hors zone"),
    (4.0400, 9.6900, 95, "dans Port de Douala à 95 km/h : zone interdite + excès de vitesse"),
    (4.0250, 9.7050, 50, "hors zone"),
    (4.0450, 9.7400, 40, "dans Zone Bassa : zone interdite"),
    (4.0800, 9.8000, 60, "hors zone, fin du parcours"),
]

# Le backend ignore un point à moins de 15 s du précédent.
STEP_SECONDS = 17


def read_password():
    with open(ENV_FILE, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line.startswith("DEMO_PASSWORD="):
                return line.split("=", 1)[1].strip().strip('"').strip("'")
    sys.exit("DEMO_PASSWORD absent du .env du backend")


def call(method, path, body=None, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(API + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as res:
            raw = res.read()
            return res.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, raw[:200]


def parse_points(text):
    route = []
    for part in text.split(";"):
        lat, lng, *rest = [p.strip() for p in part.split(",")]
        route.append((float(lat), float(lng), float(rest[0]) if rest else 40.0, ""))
    return route


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("driver", help="identifiant du chauffeur (ex. driver.meke)")
    parser.add_argument("--points", help='parcours personnalisé : "lat,lng,vitesse;lat,lng,vitesse;..."')
    args = parser.parse_args()

    status, res = call("POST", "/auth/login", {"identifier": args.driver, "password": read_password()})
    token = isinstance(res, dict) and (res.get("accessToken") or (res.get("data") or {}).get("accessToken") or res.get("token"))
    if not token:
        sys.exit(f"Connexion refusée pour {args.driver} (HTTP {status})")

    status, trip = call("GET", "/trips/my-active", token=token)
    if status != 200 or not isinstance(trip, dict) or not trip.get("id"):
        sys.exit("Aucun trajet en cours pour ce chauffeur : créez un trajet, puis démarrez-le depuis l'espace gestionnaire.")
    trip_id = trip["id"]
    print(f"Trajet {trip_id} ({trip.get('status')}), {len(DEFAULT_ROUTE if not args.points else parse_points(args.points))} points, un toutes les {STEP_SECONDS} s")

    route = parse_points(args.points) if args.points else DEFAULT_ROUTE
    for i, (lat, lng, speed, note) in enumerate(route, 1):
        status, ack = call("POST", f"/trips/{trip_id}/telemetry", {"lat": lat, "lng": lng, "speed": speed}, token)
        outcome = ack.get("outcome") if isinstance(ack, dict) else ack
        print(f"[{i}/{len(route)}] {lat}, {lng} à {speed:.0f} km/h  {note}  -> HTTP {status} {outcome}")
        if i < len(route):
            time.sleep(STEP_SECONDS)
    print("Terminé. Les alertes apparaissent dans l'onglet Alertes de la page Géofencing (30 s au plus en mode poll).")


if __name__ == "__main__":
    main()
