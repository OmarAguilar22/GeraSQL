package com.gerasql.parser.dto;

// Lo que un usuario puede crear. PROCEDURE incluye funciones y paquetes.
// El orden se guarda en disco: añadir los nuevos al final
public enum SystemPrivilege {
    TABLE, PROCEDURE, TRIGGER, JOB
}
