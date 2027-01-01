package com.gerasql.interprete;

import com.gerasql.catalog.Catalog;
import com.gerasql.catalog.TableSchema;
import com.gerasql.lexer.app.Lexer;
import com.gerasql.parser.app.CreateJob;
import com.gerasql.parser.app.Parser;
import com.gerasql.parser.dto.Column;
import com.gerasql.storage.StorageEngine;
import com.gerasql.storage.StorageEngine.Ubicacion;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// Tareas programadas, guardadas en una tabla normal
public class Jobs {

    public static final String TABLA = "SYS_JOBS";

    private static final List<Column> COLUMNAS = List.of(
            new Column("NOMBRE", "TEXT"),
            new Column("DUENO", "TEXT"),
            new Column("HORARIO", "TEXT"),
            // Minutos desde 1970, para poder compararlo
            new Column("PROXIMO_MINUTO", "INT"),
            new Column("PROXIMA", "TEXT"),
            new Column("ULTIMA", "TEXT"),
            new Column("RESULTADO", "TEXT"),
            new Column("FUENTE", "TEXT")
    );

    private static final int NOMBRE = 0;
    private static final int DUENO = 1;
    private static final int PROXIMO_MINUTO = 3;
    private static final int FUENTE = 7;

    private static final int MAX_RESULTADO = 200;

    private static final DateTimeFormatter FORMATO = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public record Job(String dueno, CreateJob definicion) {
    }

    private final Catalog catalog;
    private final StorageEngine storage;

    public Jobs(Catalog catalog, StorageEngine storage) {
        this.catalog = catalog;
        this.storage = storage;
    }

    public void crear(CreateJob job, String fuente, String dueno, Instant ahora) {

        if (buscar(job.nombre()) != null) {
            throw new IllegalArgumentException("Ya existe el job " + job.nombre());
        }

        Instant proxima = siguiente(job, ahora);

        if (!catalog.existeTabla(TABLA)) {
            catalog.crearTabla(new TableSchema(TABLA, COLUMNAS, null));
        }

        List<Object> fila = new ArrayList<>(List.of(
                job.nombre(), dueno, job.cron(), minuto(proxima), texto(proxima)
        ));

        fila.add(null);
        fila.add(null);
        fila.add(fuente);

        storage.insertar(catalog.buscarTabla(TABLA), fila);
    }

    // La instrucción con la que se creó cada uno, por su nombre
    public Map<String, String> fuentes() {

        Map<String, String> fuentes = new LinkedHashMap<>();

        for (Ubicacion job : filas()) {
            List<Object> fila = job.fila().getValores();
            fuentes.put((String) fila.get(NOMBRE), (String) fila.get(FUENTE));
        }

        return fuentes;
    }

    public void eliminar(String nombre) {
        storage.eliminar(catalog.buscarTabla(TABLA), List.of(exigir(nombre)));
    }

    public String duenoDe(String nombre) {
        return (String) exigir(nombre).fila().getValores().get(DUENO);
    }

    public boolean tieneJobs(String usuario) {
        return filas().stream().anyMatch(u -> usuario.equals(u.fila().getValores().get(DUENO)));
    }

    public List<Job> pendientes(Instant ahora) {

        List<Job> jobs = new ArrayList<>();

        for (Ubicacion ubicacion : filas()) {

            List<Object> fila = ubicacion.fila().getValores();

            if ((Integer) fila.get(PROXIMO_MINUTO) <= minuto(ahora)) {
                jobs.add(new Job(
                        (String) fila.get(DUENO),
                        (CreateJob) new Parser(Lexer.analizar((String) fila.get(FUENTE))).parse()
                ));
            }
        }

        return jobs;
    }

    // Las ejecuciones que se perdieron con la base cerrada no se acumulan: cuentan como una
    public void registrar(CreateJob job, String resultado, Instant ahora) {

        Ubicacion ubicacion = exigir(job.nombre());
        Instant proxima = siguiente(job, ahora);
        List<Object> fila = new ArrayList<>(ubicacion.fila().getValores());

        fila.set(PROXIMO_MINUTO, minuto(proxima));
        fila.set(PROXIMO_MINUTO + 1, texto(proxima));
        fila.set(PROXIMO_MINUTO + 2, texto(ahora));
        fila.set(PROXIMO_MINUTO + 3, resultado.substring(0, Math.min(resultado.length(), MAX_RESULTADO)));

        storage.actualizar(catalog.buscarTabla(TABLA), List.of(ubicacion), List.of(fila));
    }

    private List<Ubicacion> filas() {
        return catalog.existeTabla(TABLA) ? storage.recorrer(catalog.buscarTabla(TABLA)) : List.of();
    }

    private Ubicacion buscar(String nombre) {
        return filas().stream()
                .filter(u -> nombre.equalsIgnoreCase((String) u.fila().getValores().get(NOMBRE)))
                .findFirst().orElse(null);
    }

    private Ubicacion exigir(String nombre) {

        Ubicacion job = buscar(nombre);

        if (job == null) {
            throw new IllegalArgumentException("No existe el job " + nombre);
        }

        return job;
    }

    private static Instant siguiente(CreateJob job, Instant ahora) {
        return new Cron(job.cron()).siguiente(LocalDateTime.ofInstant(ahora, ZoneId.systemDefault()))
                .atZone(ZoneId.systemDefault()).toInstant();
    }

    private static int minuto(Instant momento) {
        return Math.toIntExact(momento.getEpochSecond() / 60);
    }

    private static String texto(Instant momento) {
        return FORMATO.format(momento.atZone(ZoneId.systemDefault()));
    }
}
