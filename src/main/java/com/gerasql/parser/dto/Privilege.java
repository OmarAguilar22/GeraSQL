package com.gerasql.parser.dto;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

// El orden se guarda en disco: añadir los nuevos al final
public enum Privilege {
    SELECT, INSERT, UPDATE, DELETE, REFERENCES,

    // El único que es de un programa y no de una tabla
    EXECUTE;

    public static final Set<Privilege> DE_TABLA = Collections.unmodifiableSet(EnumSet.complementOf(EnumSet.of(EXECUTE)));
}
