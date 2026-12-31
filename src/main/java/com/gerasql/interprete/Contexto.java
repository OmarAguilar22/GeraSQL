package com.gerasql.interprete;

import com.gerasql.catalog.User;

import java.util.List;

// Con qué permisos y variables se ejecuta una instrucción. Todos los usuarios deben tener el permiso:
// así, llamar a la rutina de otro no le presta los permisos de quien la llama, ni al revés.
// ambito es null fuera de los programas; salida es null donde un SELECT suelto no tiene quien lo lea
record Contexto(
        List<User> usuarios,
        boolean soloLectura,
        int profundidad,
        String paquete,
        Ambito ambito,
        List<String> salida
) {
}
