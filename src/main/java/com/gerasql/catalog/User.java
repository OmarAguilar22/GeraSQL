package com.gerasql.catalog;

import com.gerasql.parser.dto.Privilege;
import com.gerasql.parser.dto.SystemPrivilege;
import com.gerasql.storage.Credencial;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public class User {

    // Dueño de lo que crean los administradores
    public static final User SISTEMA = new User("SISTEMA", true);

    private final String nombre;
    private final boolean admin;
    private final Set<SystemPrivilege> creacion = EnumSet.noneOf(SystemPrivilege.class);
    private final Map<String, Set<Privilege>> privilegios = new TreeMap<>();

    // null en SISTEMA
    private Credencial credencial;

    User(String nombre, boolean admin) {
        this.nombre = nombre;
        this.admin = admin;
    }

    public String getNombre() {
        return nombre;
    }

    public boolean isAdmin() {
        return admin;
    }

    public Credencial getCredencial() {
        return credencial;
    }

    void setCredencial(Credencial credencial) {
        this.credencial = credencial;
    }

    Set<SystemPrivilege> getCreacion() {
        return creacion;
    }

    Map<String, Set<Privilege>> getPrivilegios() {
        return privilegios;
    }

    public boolean puedeCrear(SystemPrivilege privilegio) {
        return admin || creacion.contains(privilegio);
    }

    // Los objetos sin dueño son de los administradores
    public boolean esDueno(String dueno) {
        return admin || nombre.equals(dueno);
    }

    boolean puede(Privilege privilegio, String tableName) {
        return admin || privilegios.getOrDefault(normalizar(tableName), Set.of()).contains(privilegio);
    }

    void conceder(Set<Privilege> nuevos, String tableName) {
        privilegios.computeIfAbsent(normalizar(tableName), t -> EnumSet.noneOf(Privilege.class)).addAll(nuevos);
    }

    void revocar(Set<Privilege> quitados, String tableName) {

        Set<Privilege> actuales = privilegios.get(normalizar(tableName));

        if (actuales != null && actuales.removeAll(quitados) && actuales.isEmpty()) {
            privilegios.remove(normalizar(tableName));
        }
    }

    private static String normalizar(String tableName) {
        return tableName.toUpperCase(Locale.ROOT);
    }
}
