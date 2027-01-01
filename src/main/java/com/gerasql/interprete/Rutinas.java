package com.gerasql.interprete;

import com.gerasql.catalog.Catalog;
import com.gerasql.catalog.TableSchema;
import com.gerasql.catalog.User;
import com.gerasql.lexer.app.Lexer;
import com.gerasql.parser.app.CreateObject;
import com.gerasql.parser.app.DropObject;
import com.gerasql.parser.app.Parser;
import com.gerasql.parser.dto.Column;
import com.gerasql.parser.dto.Privilege;
import com.gerasql.parser.dto.Routine;
import com.gerasql.storage.Registro;
import com.gerasql.storage.StorageEngine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

// Funciones, procedimientos, triggers y paquetes. Su texto se guarda en una tabla normal,
// así que las transacciones, el WAL y el cifrado también les sirven
public class Rutinas {

    public static final String TABLA = "SYS_OBJETOS";

    static final Set<String> SISTEMA = Set.of(TABLA, Jobs.TABLA, Esquemas.TABLA, Secuencias.TABLA, Secuencias.INCREMENTOS,
            Registro.TABLA, Registro.LLAVES);

    private static final List<Column> COLUMNAS = List.of(
            new Column("TIPO", "TEXT"),
            new Column("NOMBRE", "TEXT"),
            new Column("PARTE", "INT"),
            new Column("FUENTE", "TEXT")
    );

    // El texto se reparte en varias filas: una fila no puede pasar de una página
    private static final int MAX_PARTE = 900;

    private final Catalog catalog;
    private final StorageEngine storage;

    private final Map<String, CreateObject> objetos = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    // Las de un paquete se guardan como PAQUETE.NOMBRE
    private final Map<String, Routine> rutinas = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    public Rutinas(Catalog catalog, StorageEngine storage) {
        this.catalog = catalog;
        this.storage = storage;
        cargar();
    }

    // Descarta lo que haya en memoria y lo vuelve a leer de la tabla
    public final void cargar() {

        objetos.clear();
        rutinas.clear();

        fuentes().values().forEach(f -> registrar((CreateObject) new Parser(Lexer.analizar(f)).parse()));
    }

    // La instrucción con la que se creó cada objeto, por su nombre
    public Map<String, String> fuentes() {

        if (!catalog.existeTabla(TABLA)) {
            return Map.of();
        }

        Map<String, Map<Integer, String>> partes = new TreeMap<>();

        for (StorageEngine.Ubicacion ubicacion : storage.recorrer(catalog.buscarTabla(TABLA))) {
            List<Object> fila = ubicacion.fila().getValores();
            partes.computeIfAbsent((String) fila.get(1), n -> new TreeMap<>())
                    .put((Integer) fila.get(2), (String) fila.get(3));
        }

        Map<String, String> fuentes = new LinkedHashMap<>();
        partes.forEach((nombre, p) -> fuentes.put(nombre, String.join("", p.values())));

        return fuentes;
    }

    // dueno es null si lo crea un administrador
    public void crear(CreateObject objeto, String fuente, String dueno) {

        if (Parser.AGREGADOS.contains(objeto.nombre().toUpperCase(Locale.ROOT)) || Funciones.existe(objeto.nombre())) {
            throw new IllegalArgumentException(objeto.nombre() + " es una función del sistema");
        }

        CreateObject anterior = objetos.get(objeto.nombre());

        if (anterior != null) {

            if (!objeto.reemplazar() || !anterior.tipo().equals(objeto.tipo())) {
                throw new IllegalArgumentException(
                        "Ya existe " + anterior.tipo() + " con el nombre " + anterior.nombre()
                );
            }

            // Al reemplazar se conserva el dueño, y con él los permisos con que se ejecuta
            dueno = catalog.duenoDe(anterior.nombre());
            eliminar(new DropObject(anterior.tipo(), anterior.nombre()));
        }

        if (objeto instanceof CreateObject.CreateTrigger trigger) {
            impedirSistema(trigger.tableName());
            catalog.buscarTabla(trigger.tableName());
        }

        registrar(objeto);
        catalog.cambiarDueno(objeto.nombre(), dueno);

        if (!catalog.existeTabla(TABLA)) {
            catalog.crearTabla(new TableSchema(TABLA, COLUMNAS, null));
        }

        TableSchema schema = catalog.buscarTabla(TABLA);

        for (int inicio = 0, parte = 0; inicio < fuente.length(); parte++) {

            int fin = Math.min(inicio + MAX_PARTE, fuente.length());

            // No separar un carácter que ocupa dos posiciones
            if (Character.isHighSurrogate(fuente.charAt(fin - 1)) && fin < fuente.length()) {
                fin--;
            }

            storage.insertar(schema, List.of(objeto.tipo(), objeto.nombre(), parte, fuente.substring(inicio, fin)));
            inicio = fin;
        }
    }

    public void eliminar(DropObject drop) {

        CreateObject objeto = objetos.get(drop.nombre());

        if (objeto == null || !objeto.tipo().equals(drop.tipo())) {
            throw new IllegalArgumentException("No existe " + drop.tipo() + " " + drop.nombre());
        }

        TableSchema schema = catalog.buscarTabla(TABLA);

        storage.eliminar(schema, storage.recorrer(schema).stream()
                .filter(u -> objeto.nombre().equals(u.fila().getValores().get(1)))
                .toList());

        catalog.cambiarDueno(objeto.nombre(), null);
        objetos.remove(objeto.nombre());
        rutinas.values().removeIf(r ->
                objeto.nombre().equalsIgnoreCase(r.paquete() == null ? r.nombre() : r.paquete()));
    }

    public boolean existe(String nombre) {
        return objetos.containsKey(nombre);
    }

    User dueno(Routine rutina) {
        return catalog.usuarioDueno(rutina.paquete() == null ? rutina.nombre() : rutina.paquete());
    }

    public void eliminarTriggers(String tableName) {
        for (CreateObject objeto : List.copyOf(objetos.values())) {
            if (objeto instanceof CreateObject.CreateTrigger t && t.tableName().equalsIgnoreCase(tableName)) {
                eliminar(new DropObject("TRIGGER", t.nombre()));
            }
        }
    }

    private void registrar(CreateObject objeto) {

        objetos.put(objeto.nombre(), objeto);

        switch (objeto) {

            case CreateObject.CreateRoutine creada -> rutinas.put(creada.nombre(), creada.rutina());

            case CreateObject.CreatePackage paquete -> {
                for (Routine rutina : paquete.rutinas()) {
                    if (rutinas.put(paquete.nombre() + "." + rutina.nombre(), rutina) != null) {
                        throw new IllegalArgumentException("Rutina repetida en el paquete: " + rutina.nombre());
                    }
                }
            }

            case CreateObject.CreateTrigger trigger -> {
            }
        }
    }

    // Una función creada antes de que el sistema tuviera otra con ese nombre sigue siendo la que se usa
    boolean sustituye(String nombre, String paquete) {
        return Funciones.NUEVAS.contains(nombre.toUpperCase(Locale.ROOT))
                && (rutinas.containsKey(nombre) || paquete != null && rutinas.containsKey(paquete + "." + nombre));
    }

    // Dentro de un paquete, sus rutinas se pueden llamar sin indicarlo
    Routine buscar(String nombre, String paquete) {

        Routine rutina = paquete == null ? null : rutinas.get(paquete + "." + nombre);

        if (rutina == null) {
            rutina = rutinas.get(nombre);
        }

        if (rutina == null) {
            throw new IllegalArgumentException("No existe la función o procedimiento " + nombre);
        }

        return rutina;
    }

    // En orden alfabético
    List<CreateObject.CreateTrigger> triggers(String tableName, boolean antes, Privilege evento) {

        List<CreateObject.CreateTrigger> encontrados = new ArrayList<>();

        for (CreateObject objeto : objetos.values()) {
            if (objeto instanceof CreateObject.CreateTrigger trigger
                    && trigger.antes() == antes
                    && trigger.evento() == evento
                    && trigger.tableName().equalsIgnoreCase(tableName)) {
                encontrados.add(trigger);
            }
        }

        return encontrados;
    }

    // Modificarla a mano dejaría programas que no se pueden cargar
    public static void impedirSistema(String tableName) {
        if (SISTEMA.contains(tableName.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException(tableName + " es una tabla del sistema");
        }
    }
}
