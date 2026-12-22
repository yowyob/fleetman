package com.yowyob.fleet.domain.model;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Désigne le constructeur que MapStruct doit utiliser quand un type en a plusieurs (MapStruct
 * reconnaît toute annotation dont le nom simple est {@code Default}).
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.CONSTRUCTOR)
public @interface Default {
}
