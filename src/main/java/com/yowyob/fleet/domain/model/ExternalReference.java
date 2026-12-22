package com.yowyob.fleet.domain.model;

/** Identifiant d'un autre système attaché à un objet FleetMan (mission, arrêt) : { system, type, id }. */
public record ExternalReference(String system, String type, String id) {}
