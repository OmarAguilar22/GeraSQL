package com.gerasql.interprete;

import com.gerasql.catalog.Catalog;
import com.gerasql.catalog.Check;
import com.gerasql.catalog.ForeignKey;
import com.gerasql.catalog.Index;
import com.gerasql.catalog.TableSchema;
import com.gerasql.catalog.User;
import com.gerasql.parser.app.AgregarColumna;
import com.gerasql.parser.app.CreateTable;
import com.gerasql.parser.app.QuitarColumna;
import com.gerasql.parser.dto.Column;
import com.gerasql.parser.dto.Constraint;
import com.gerasql.parser.dto.Privilege;
import com.gerasql.storage.StorageEngine;
import com.gerasql.storage.Tipos;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

// Tablas, claves e índices. Si algo falla, quien llama debe deshacer la instrucción
public class Restricciones {

    private static final Set<String> TIPOS_DE_RUTA =
            Set.of("TEXT", "INT", "BIGINT", "DECIMAL", "FLOAT", "BOOL", "DATE", "UUID");

    private final Catalog catalog;
    private final StorageEngine storage;
    private final Rutinas rutinas;
    private final Interprete interprete;

    public Restricciones(Catalog catalog, StorageEngine storage, Rutinas rutinas, Interprete interprete) {
        this.catalog = catalog;
        this.storage = storage;
        this.rutinas = rutinas;
        this.interprete = interprete;
    }

    public void crearTabla(CreateTable create, User usuario) {

        String esquema = Esquemas.de(create.tableName());

        if (esquema != null) {
            new Esquemas(catalog, storage).exigir(esquema);
        }

        TableSchema schema = new TableSchema(
                create.tableName().toUpperCase(Locale.ROOT),
                create.columnas(),
                usuario.isAdmin() ? null : usuario.getNombre()
        );

        create.noNulas().forEach(columna -> schema.getNoNulas().add(schema.indiceColumna(columna)));
        catalog.crearTabla(schema);

        schema.getColumnas().forEach(columna -> prepararDefecto(schema, columna));

        // Las claves foráneas al final: pueden apuntar a la PRIMARY KEY de la misma tabla
        create.restricciones().stream().filter(Constraint.Index.class::isInstance)
                .forEach(r -> agregar(schema, r, usuario));
        create.restricciones().stream().filter(Constraint.Check.class::isInstance)
                .forEach(r -> agregar(schema, r, usuario));
        create.restricciones().stream().filter(Constraint.ForeignKey.class::isInstance)
                .forEach(r -> agregar(schema, r, usuario));
    }

    private void prepararDefecto(TableSchema schema, Column columna) {

        if (columna.esSerial(schema.getTableName())) {
            new Secuencias(catalog, storage).crear(
                    Column.secuencia(schema.getTableName(), columna.getNombre()), 1, 1, schema.getDueno());
        }

        if (columna.getDefecto() != null) {
            interprete.comprobarDefecto(schema, columna);
        }
    }

    // false si ya estaba y se pidió IF NOT EXISTS
    public boolean agregarColumna(TableSchema schema, AgregarColumna nueva, User usuario) {

        Column columna = nueva.columna();

        if (nueva.siNoExiste() && schema.getColumnas().stream()
                .anyMatch(c -> c.getNombre().equalsIgnoreCase(columna.getNombre()))) {
            return false;
        }

        schema.agregarColumna(columna);
        catalog.guardar();
        prepararDefecto(schema, columna);

        // Sin DEFAULT no hay nada que escribir: las filas que ya están se leen con NULL
        if (columna.getDefecto() != null) {
            interprete.rellenar(schema, columna);
        }

        nueva.noNulas().forEach(nombre -> cambiarNoNula(schema, new Constraint.NoNula(nombre, true)));
        nueva.restricciones().forEach(r -> agregar(schema, r, usuario));

        return true;
    }

    // Las demás tablas con una clave foránea hacia esta
    public List<TableSchema> apuntanA(TableSchema schema) {
        return catalog.getSchemas().values().stream().filter(otra -> otra != schema
                && otra.getForaneas().stream().anyMatch(f -> f.tabla().equals(schema.getTableName()))).toList();
    }

    public void eliminarTabla(TableSchema schema, boolean cascada) {

        for (TableSchema otra : apuntanA(schema)) {

            if (!cascada) {
                throw new IllegalArgumentException(
                        otra.getTableName() + " tiene una clave foránea hacia " + schema.getTableName()
                );
            }

            otra.getForaneas().removeIf(f -> f.tabla().equals(schema.getTableName()));
            catalog.guardar();
        }

        rutinas.eliminarTriggers(schema.getTableName());
        storage.eliminarTabla(schema);

        for (Column columna : schema.getColumnas()) {
            if (columna.esSerial(schema.getTableName())) {
                new Secuencias(catalog, storage).eliminar(Column.secuencia(schema.getTableName(), columna.getNombre()));
            }
        }
    }

    public void agregar(TableSchema schema, Constraint restriccion, User usuario) {

        switch (restriccion) {
            case Constraint.Index indice -> agregarIndice(schema, indice);
            case Constraint.ForeignKey foranea -> agregarForanea(schema, foranea, usuario);
            case Constraint.Check check -> agregarCheck(schema, check);
            case Constraint.QuitarCheck quitar -> {
                if (!schema.getChecks().removeIf(c -> c.nombre().equalsIgnoreCase(quitar.nombre()))) {
                    throw new IllegalArgumentException("No existe el CHECK " + quitar.nombre() + " en " + schema.getTableName());
                }
            }
            case Constraint.NoNula noNula -> cambiarNoNula(schema, noNula);
            case Constraint.Tipo cambio -> cambiarTipo(schema, cambio);
            case Constraint.Nombre cambio -> renombrar(schema, cambio);
            case Constraint.Defecto cambio -> cambiarDefecto(schema, cambio);
        }

        catalog.guardar();
    }

    private void agregarCheck(TableSchema schema, Constraint.Check definicion) {

        String nombre = definicion.nombre();

        for (int n = 1; nombre == null; n++) {
            nombre = tieneCheck(schema, "CHECK_" + n) ? null : "CHECK_" + n;
        }

        if (tieneCheck(schema, nombre)) {
            throw new IllegalArgumentException("El CHECK " + nombre + " ya existe en " + schema.getTableName());
        }

        Check check = new Check(nombre.toUpperCase(Locale.ROOT), definicion.expresion());

        interprete.comprobarCheck(schema, check);
        schema.getChecks().add(check);
        comprobarFilas(schema);
    }

    private static boolean tieneCheck(TableSchema schema, String nombre) {
        return schema.getChecks().stream().anyMatch(c -> c.nombre().equalsIgnoreCase(nombre));
    }

    private void comprobarFilas(TableSchema schema) {
        Consumer<List<Object>> checks = interprete.checks(schema);
        storage.recorrer(schema).forEach(u -> checks.accept(u.fila().getValores()));
    }

    // Tras cambiar las columnas: un CHECK guarda sus nombres
    private void comprobarChecks(TableSchema schema) {
        for (Check check : schema.getChecks()) {
            try {
                interprete.comprobarCheck(schema, check);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Lo impide el CHECK " + check.nombre() + " (" + check.expresion()
                        + "). Quítalo antes con ALTER TABLE " + schema.getTableName() + " DROP CONSTRAINT " + check.nombre(), e);
            }
        }
    }

    private void cambiarNoNula(TableSchema schema, Constraint.NoNula cambio) {

        int k = schema.indiceColumna(cambio.columna());

        if (cambio.activar()) {
            schema.getNoNulas().add(k);
            storage.recorrer(schema).forEach(u -> StorageEngine.validarNulos(schema, u.fila().getValores()));
            return;
        }

        if (schema.getColumnas().get(k).esSerial(schema.getTableName())
                || schema.getIndices().stream().anyMatch(i -> i.primario() && i.columnas().contains(k))) {
            throw new IllegalArgumentException("Una PRIMARY KEY o SERIAL no puede ser NULL");
        }

        schema.getNoNulas().remove(k);
    }

    private void cambiarTipo(TableSchema schema, Constraint.Tipo cambio) {

        int k = schema.indiceColumna(cambio.columna());
        Column vieja = schema.getColumnas().get(k);
        Column nueva = new Column(vieja.getNombre(), cambio.tipo(), vieja.getDefecto());

        storage.cambiarTipo(schema, k, nueva, valor -> interprete.convertido(nueva, valor));
        comprobarChecks(schema);
        comprobarFilas(schema);

        for (TableSchema tabla : catalog.getSchemas().values()) {
            for (ForeignKey foranea : tabla.getForaneas()) {
                comprobarTipos(tabla, foranea.columnas(), catalog.buscarTabla(foranea.tabla()), foranea.referencias());
            }
        }

        if (nueva.getDefecto() != null) {
            interprete.comprobarDefecto(schema, nueva);
        }
    }

    // Las claves y los índices usan posiciones, pero la secuencia de un SERIAL lleva el nombre de su columna
    private void renombrar(TableSchema schema, Constraint.Nombre cambio) {

        int k = schema.indiceColumna(cambio.columna());
        Column vieja = schema.getColumnas().get(k);
        String tabla = schema.getTableName();
        boolean serial = vieja.esSerial(tabla);

        schema.cambiarColumna(k, serial ? Column.serial(tabla, cambio.nuevo(), vieja.getDeclaracion())
                : new Column(cambio.nuevo(), vieja.getDeclaracion(), vieja.getDefecto()));
        comprobarChecks(schema);

        String antes = Column.secuencia(tabla, vieja.getNombre());
        String despues = Column.secuencia(tabla, cambio.nuevo());

        if (serial && !antes.equals(despues)) {
            new Secuencias(catalog, storage).renombrar(antes, despues);
        }
    }

    // Un SERIAL deja de serlo, y su secuencia ya no hace falta
    private void cambiarDefecto(TableSchema schema, Constraint.Defecto cambio) {

        int k = schema.indiceColumna(cambio.columna());
        Column vieja = schema.getColumnas().get(k);
        Column nueva = new Column(vieja.getNombre(), vieja.getDeclaracion(), cambio.defecto());

        schema.cambiarColumna(k, nueva);

        if (nueva.getDefecto() != null) {
            interprete.comprobarDefecto(schema, nueva);
        }

        if (vieja.esSerial(schema.getTableName()) && !nueva.esSerial(schema.getTableName())) {
            new Secuencias(catalog, storage).eliminar(Column.secuencia(schema.getTableName(), vieja.getNombre()));
        }
    }

    private void agregarIndice(TableSchema schema, Constraint.Index definicion) {

        if (definicion.ruta() != null) {

            Interprete.RutaDe ruta = Interprete.rutaDe(definicion.ruta());

            if (ruta == null || ruta.ruta().pasos().stream().anyMatch(p -> p.toString().contains(Catalog.RUTA))
                    || !TIPOS_DE_RUTA.contains(Tipos.base(ruta.ruta().tipo()))) {
                throw new IllegalArgumentException("Un índice usa columnas, o un campo de un JSON: (columna ->> 'campo') o "
                        + "(CAST(columna ->> 'campo' AS tipo)), con un tipo que no dependa de la zona horaria");
            }

            crearIndice(schema, definicion.nombre(), definicion.unico(), false,
                    List.of(schema.indiceColumna(ruta.columna().nombre())), ruta.ruta());
            return;
        }

        List<Integer> columnas = columnas(schema, definicion.columnas());
        String nombre = definicion.nombre();

        if (definicion.primario()) {

            if (schema.getIndices().stream().anyMatch(Index::primario)) {
                throw new IllegalArgumentException(schema.getTableName() + " ya tiene PRIMARY KEY");
            }

            schema.getNoNulas().addAll(columnas);
            storage.recorrer(schema).forEach(u -> StorageEngine.validarNulos(schema, u.fila().getValores()));
            nombre = "PK_" + schema.getTableName();

        } else if (nombre == null) {
            nombre = nombre("UQ_", schema, columnas);
        }

        crearIndice(schema, nombre, definicion.unico(), definicion.primario(), columnas, null);
    }

    private void crearIndice(
            TableSchema schema, String nombre, boolean unico, boolean primario, List<Integer> columnas, Index.Ruta ruta
    ) {

        for (TableSchema otra : catalog.getSchemas().values()) {
            if (otra.getIndices().stream().anyMatch(i -> i.nombre().equalsIgnoreCase(nombre))) {
                throw new IllegalArgumentException("Ya existe el índice " + nombre);
            }
        }

        schema.getIndices().add(storage.crearIndice(schema, nombre, unico, primario, columnas, ruta));
    }

    // Al convertir una base en la que los índices no estaban en disco
    public void reconstruirIndices() {
        for (TableSchema schema : catalog.getSchemas().values()) {
            schema.getIndices().replaceAll(i ->
                    storage.crearIndice(schema, i.nombre(), i.unico(), i.primario(), i.columnas(), i.ruta()));
        }
    }

    private void agregarForanea(TableSchema schema, Constraint.ForeignKey definicion, User usuario) {

        Rutinas.impedirSistema(definicion.tabla());

        // Una clave foránea revela qué valores existen e impide borrarlos
        if (!usuario.isAdmin() && (!catalog.existeTabla(definicion.tabla())
                || !catalog.puede(usuario, Privilege.REFERENCES, catalog.buscarTabla(definicion.tabla())))) {
            throw new SecurityException(
                    usuario.getNombre() + " no tiene permiso de REFERENCES en " + definicion.tabla()
            );
        }

        TableSchema padre = catalog.buscarTabla(definicion.tabla());
        List<Integer> columnas = columnas(schema, definicion.columnas());
        List<Integer> referencias = columnas(padre, definicion.referencias());

        if (columnas.size() != referencias.size()) {
            throw new IllegalArgumentException("La clave foránea y sus referencias deben tener las mismas columnas");
        }

        comprobarTipos(schema, columnas, padre, referencias);
        if (!tieneIndice(padre, referencias, true)) {
            throw new IllegalArgumentException(
                    "Las columnas de " + padre.getTableName() + " deben ser PRIMARY KEY o UNIQUE, en el mismo orden"
            );
        }

        if (!tieneIndice(schema, columnas, false)) {
            crearIndice(schema, nombre("FK_", schema, columnas), false, false, columnas, null);
        }

        schema.getForaneas().add(new ForeignKey(
                columnas, padre.getTableName(), referencias, definicion.cascada()
        ));

        interprete.comprobarForaneas(schema, storage.recorrer(schema).stream().map(u -> u.fila().getValores()).toList());
    }

    private static void comprobarTipos(
            TableSchema schema, List<Integer> columnas, TableSchema padre, List<Integer> referencias
    ) {
        for (int k = 0; k < columnas.size(); k++) {

            String tipo = schema.getColumnas().get(columnas.get(k)).getTipo();
            String referido = padre.getColumnas().get(referencias.get(k)).getTipo();

            if (!tipo.equals(referido) && !(Tipos.esEntero(tipo) && Tipos.esEntero(referido))) {
                throw new IllegalArgumentException("La clave foránea y sus referencias deben ser del mismo tipo");
            }
        }
    }

    public TableSchema tablaDelIndice(String nombre) {
        return catalog.getSchemas().values().stream()
                .filter(s -> s.getIndices().stream().anyMatch(i -> i.nombre().equalsIgnoreCase(nombre)))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No existe el índice " + nombre));
    }

    public void eliminarIndice(String nombre) {

        TableSchema schema = tablaDelIndice(nombre);
        Index indice = schema.getIndices().stream()
                .filter(i -> i.nombre().equalsIgnoreCase(nombre)).findFirst().orElseThrow();

        if (indice.primario()) {
            throw new IllegalArgumentException("No se puede eliminar el índice de una PRIMARY KEY");
        }

        schema.getIndices().remove(indice);
        comprobarIndicesDeForaneas();
        storage.eliminarIndice(indice);
        catalog.guardar();
    }

    private void comprobarIndicesDeForaneas() {
        for (TableSchema tabla : catalog.getSchemas().values()) {
            for (ForeignKey foranea : tabla.getForaneas()) {
                if (!tieneIndice(tabla, foranea.columnas(), false)
                        || !tieneIndice(catalog.buscarTabla(foranea.tabla()), foranea.referencias(), true)) {
                    throw new IllegalArgumentException("Una clave foránea de " + tabla.getTableName() + " usa este índice");
                }
            }
        }
    }

    // false si no estaba y se pidió IF EXISTS. Se van con ella sus índices, sus claves foráneas y su secuencia
    public boolean quitarColumna(TableSchema schema, QuitarColumna quitar) {

        if (quitar.siExiste() && schema.getColumnas().stream()
                .noneMatch(c -> c.getNombre().equalsIgnoreCase(quitar.columna()))) {
            return false;
        }

        int k = schema.indiceColumna(quitar.columna());
        Column columna = schema.getColumnas().get(k);
        String nombre = schema.getTableName();

        if (schema.getColumnas().size() == 1) {
            throw new IllegalArgumentException("No se puede quitar la única columna de " + nombre);
        }

        schema.getForaneas().removeIf(f -> f.columnas().contains(k));

        for (TableSchema tabla : catalog.getSchemas().values()) {

            if (tabla.getForaneas().stream().anyMatch(f -> f.tabla().equals(nombre) && f.referencias().contains(k))) {
                throw new IllegalArgumentException(
                        tabla.getTableName() + " tiene una clave foránea hacia " + nombre + "." + columna.getNombre());
            }

            tabla.getForaneas().replaceAll(f -> new ForeignKey(
                    tabla == schema ? sinColumna(f.columnas(), k) : f.columnas(), f.tabla(),
                    f.tabla().equals(nombre) ? sinColumna(f.referencias(), k) : f.referencias(), f.cascada()));
        }

        storage.quitarColumna(schema, k);
        comprobarChecks(schema);
        comprobarIndicesDeForaneas();
        catalog.guardar();

        if (columna.esSerial(nombre)) {
            new Secuencias(catalog, storage).eliminar(Column.secuencia(nombre, columna.getNombre()));
        }

        return true;
    }

    private static List<Integer> sinColumna(List<Integer> columnas, int k) {
        return columnas.stream().map(c -> TableSchema.sinColumna(c, k)).toList();
    }

    private static boolean tieneIndice(TableSchema schema, List<Integer> columnas, boolean unico) {
        return schema.getIndices().stream().anyMatch(i -> i.ruta() == null && i.columnas().equals(columnas) && (i.unico() || !unico));
    }

    private static List<Integer> columnas(TableSchema schema, List<String> nombres) {

        List<Integer> columnas = nombres.stream().map(schema::indiceColumna).toList();

        if (new HashSet<>(columnas).size() != columnas.size()) {
            throw new IllegalArgumentException("Columna repetida en la clave o el índice");
        }

        return columnas;
    }

    private static String nombre(String prefijo, TableSchema schema, List<Integer> columnas) {

        StringBuilder nombre = new StringBuilder(prefijo + schema.getTableName().replace(".", "__"));

        columnas.forEach(k -> nombre.append('_').append(schema.getColumnas().get(k).getNombre().toUpperCase(Locale.ROOT)));

        return nombre.toString();
    }
}
