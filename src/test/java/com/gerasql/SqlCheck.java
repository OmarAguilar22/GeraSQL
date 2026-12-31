package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

// Sin JUnit: ejecutar main; lanza AssertionError si algo falla
public class SqlCheck {

    private static Executor executor;

    public static void main(String[] args) throws Exception {

        Path archivo = Files.createTempFile("gerasql", ".db");

        try {
            executor = abrir(archivo);
            consultas();
            paginas(archivo);
            executor.close();

            Files.writeString(archivo, "no es una base".repeat(500));
            try {
                new Executor(archivo);
                throw new AssertionError("Debió rechazar un archivo ajeno");
            } catch (IllegalStateException e) {
                // esperado
            }
        } finally {
            executor.close();
            Files.delete(archivo);
            Files.deleteIfExists(Path.of(archivo + "-log1"));
        }

        System.out.println("OK");
    }

    // Compara la base con un mapa en memoria tras miles de operaciones al azar y varias reaperturas
    private static void paginas(Path archivo) throws Exception {

        Random azar = new Random(1);
        String[] tablas = {"p", "q"};
        Map<String, Map<Integer, String>> modelo = Map.of("p", new TreeMap<>(), "q", new TreeMap<>());

        for (String tabla : tablas) {
            sql("CREATE TABLE " + tabla + " (id INT, s TEXT)");
        }

        for (int i = 0; i < 4000; i++) {

            String tabla = tablas[azar.nextInt(2)];
            Map<Integer, String> filas = modelo.get(tabla);
            int id = azar.nextInt(300);
            String texto = "ñ".repeat(azar.nextInt(10) == 0 ? azar.nextInt(2000) : azar.nextInt(60));

            if (!filas.containsKey(id)) {
                sql("INSERT INTO " + tabla + " VALUES (" + id + ", '" + texto + "')");
                filas.put(id, texto);
            } else if (azar.nextBoolean()) {
                igual("Registros actualizados: 1", sql("UPDATE " + tabla + " SET s = '" + texto + "' WHERE id = " + id));
                filas.put(id, texto);
            } else {
                igual("Registros eliminados: 1", sql("DELETE FROM " + tabla + " WHERE id = " + id));
                filas.remove(id);
            }

            if (i % 500 == 499) {
                executor.close();
                executor = abrir(archivo);
                for (String t : tablas) {
                    comparar(t, modelo.get(t));
                }
            }
        }

        // UPDATE masivo que obliga a mover filas de página
        String largo = "x".repeat(1000);
        igual("Registros actualizados: " + modelo.get("p").size(), sql("UPDATE p SET s = '" + largo + "'"));
        modelo.get("p").replaceAll((id, s) -> largo);
        comparar("p", modelo.get("p"));
        comparar("q", modelo.get("q"));

        // Lo borrado se reutiliza: el archivo no crece
        long antes = Files.size(archivo);
        sql("DELETE FROM p");
        for (int id : modelo.get("p").keySet()) {
            sql("INSERT INTO p VALUES (" + id + ", '" + largo + "')");
        }
        comparar("p", modelo.get("p"));
        igual("" + antes, "" + Files.size(archivo));

        // Justo lo que cabe en una página (INT 5 + TEXT 5 + 4066) y un byte más, que ya va aparte
        sql("INSERT INTO q VALUES (1000, '" + "x".repeat(4066) + "')");
        sql("INSERT INTO q VALUES (1001, '" + "x".repeat(4067) + "')");
        igual("Registros eliminados: 1", sql("DELETE FROM q WHERE s = '" + "x".repeat(4067) + "'"));
        igual("Registros eliminados: 1", sql("DELETE FROM q WHERE id = 1000"));
        comparar("q", modelo.get("q"));

        // Un catálogo de varias páginas, y las páginas de una tabla borrada se reutilizan
        for (int i = 0; i < 60; i++) {
            sql("CREATE TABLE r" + i + " (" + "c".repeat(200) + " INT, s TEXT)");
        }

        for (int i = 0; i < 40; i++) {
            sql("INSERT INTO r0 VALUES (1, '" + largo + "')");
        }

        antes = Files.size(archivo);
        sql("DROP TABLE r0");
        falla("SELECT * FROM r0");
        sql("CREATE TABLE r0 (n INT, s TEXT)");
        filas("SELECT * FROM r0");

        for (int i = 0; i < 40; i++) {
            sql("INSERT INTO r0 VALUES (1, '" + largo + "')");
        }

        igual("" + antes, "" + Files.size(archivo));

        executor.close();
        executor = abrir(archivo);
        comparar("p", modelo.get("p"));
        comparar("q", modelo.get("q"));
        filas("SELECT id FROM t", "3", "4");
    }

    private static void comparar(String tabla, Map<Integer, String> esperado) {

        Map<Integer, String> actual = new TreeMap<>();

        sql("SELECT * FROM " + tabla).lines().skip(2).forEach(linea -> {
            String[] partes = linea.split("\t", -1);
            if (actual.put(Integer.valueOf(partes[0]), partes[1]) != null) {
                throw new AssertionError("Fila duplicada en " + tabla + ": " + partes[0]);
            }
        });

        if (!esperado.equals(actual)) {
            throw new AssertionError("La tabla " + tabla + " no coincide con el modelo");
        }
    }

    private static void consultas() {

        sql("CREATE TABLE users (id INT, nombre TEXT, edad INT)");
        sql("INSERT INTO users VALUES (1, 'Ana', 20)");
        sql("INSERT INTO users VALUES (2, 'Omar', 30)");
        sql("INSERT INTO users VALUES (3, 'Pedro', 40)");

        // Proyección, en el orden pedido y sin distinguir mayúsculas
        filas("SELECT edad, NOMBRE FROM users WHERE id = 1", "20\tAna");

        // Comparaciones
        filas("SELECT id FROM users WHERE edad != 30", "1", "3");
        filas("SELECT id FROM users WHERE edad <> 30", "1", "3");
        filas("SELECT id FROM users WHERE edad < 30", "1");
        filas("SELECT id FROM users WHERE edad<=30;", "1", "2");
        filas("SELECT id FROM users WHERE edad > 30", "3");
        filas("SELECT id FROM users WHERE edad >= 30", "2", "3");
        filas("SELECT id FROM users WHERE nombre = 'Omar'", "2");
        filas("SELECT id FROM users WHERE id = 99");

        // Errores: ninguno debe modificar datos
        falla("SELECT apellido FROM users");
        falla("SELECT * FROM users WHERE edad = 'x'");
        falla("SELECT * FROM users WHERE edad ! 3");
        falla("SELECT * FROM users WHERE");
        falla("UPDATE users SET edad = 1, nombre = 5");
        falla("UPDATE users SET edad = 1, EDAD = 2");
        falla("UPDATE users SET edad > 1");
        falla("DELETE FROM users WHERE apellido = 'x'");
        falla("DELETE users");
        falla("INSERT INTO users VALUES (99999999999, 'x', 1)");
        filas("SELECT edad FROM users", "20", "30", "40");

        // UPDATE y DELETE
        igual("Registros actualizados: 1", sql("UPDATE users SET nombre = 'Eva', edad = 21 WHERE id = 1"));
        filas("SELECT * FROM users WHERE id = 1", "1\tEva\t21");
        igual("Registros eliminados: 1", sql("DELETE FROM users WHERE id = 2"));
        filas("SELECT id FROM users", "1", "3");
        igual("Registros actualizados: 2", sql("UPDATE users SET edad = 0"));
        igual("Registros eliminados: 2", sql("DELETE FROM users"));
        filas("SELECT * FROM users");

        // Columnas repetidas: falla y no deja la tabla creada
        falla("CREATE TABLE t (id INT, ID TEXT)");
        falla("SELECT * FROM t");

        // Números negativos y NULL
        sql("CREATE TABLE t (id INT, n INT, s TEXT)");
        sql("INSERT INTO t VALUES (1, -5, 'a')");
        sql("INSERT INTO t VALUES (2, NULL, 'b')");
        sql("INSERT INTO t VALUES (3, 7, null)");
        sql("INSERT INTO t VALUES (4, -2147483648, 'NULL')");
        falla("INSERT INTO t VALUES (5, -2147483649, 'x')");

        filas("SELECT n FROM t WHERE id <= 2", "-5", "NULL");
        filas("SELECT id FROM t WHERE n=-5", "1");
        filas("SELECT id FROM t WHERE n < 0", "1", "4");
        filas("SELECT id FROM t WHERE n IS NULL", "2");
        filas("SELECT id FROM t WHERE s is not null", "1", "2", "4");
        filas("SELECT id FROM t WHERE n = NULL");
        filas("SELECT id FROM t WHERE n != 7", "1", "4");

        // AND, OR, precedencia y paréntesis
        filas("SELECT id FROM t WHERE n < 0 AND s = 'a'", "1");
        filas("SELECT id FROM t WHERE id = 1 OR id = 2 AND n = 7", "1");
        filas("SELECT id FROM t WHERE (id = 1 OR id = 3) AND n = 7", "3");
        filas("SELECT id FROM t WHERE id = 1 OR id = 2 OR n IS NULL", "1", "2");
        falla("SELECT id FROM t WHERE id = 1 AND");
        falla("SELECT id FROM t WHERE (id = 1");
        falla("SELECT id FROM t WHERE id = 1 OR nada = 2");

        // ORDER BY: NULL primero en ASC, columnas no devueltas, varias columnas
        filas("SELECT id FROM t ORDER BY n", "2", "4", "1", "3");
        filas("SELECT id FROM t ORDER BY n DESC;", "3", "1", "4", "2");
        filas("SELECT id FROM t WHERE id > 1 order by s asc", "3", "4", "2");
        sql("CREATE TABLE o (a INT, b TEXT)");
        sql("INSERT INTO o VALUES (1, 'x')");
        sql("INSERT INTO o VALUES (2, 'y')");
        sql("INSERT INTO o VALUES (1, 'z')");
        filas("SELECT * FROM o ORDER BY a DESC, b DESC", "2\ty", "1\tz", "1\tx");
        filas("SELECT b FROM o ORDER BY a, b", "x", "z", "y");
        falla("SELECT * FROM o ORDER BY nada");
        falla("SELECT * FROM o ORDER a");
        falla("SELECT * FROM o ORDER BY a,");
        falla("SELECT * FROM o ORDER BY a WHERE a = 1");
        falla("DELETE FROM o ORDER BY a");

        falla("UPDATE t SET n = NULL, N = 1");
        igual("Registros actualizados: 2", sql("UPDATE t SET n = NULL WHERE id = 1 OR id = 3"));
        filas("SELECT id FROM t WHERE n IS NULL", "1", "2", "3");
        igual("Registros eliminados: 2", sql("DELETE FROM t WHERE n IS NULL AND s IS NOT NULL"));
        filas("SELECT id FROM t", "3", "4");
    }

    static Executor abrir(Path archivo) {

        Executor executor = new Executor(archivo);
        char[] password = "secreto-admin".toCharArray();

        if (executor.sinUsuarios()) {
            executor.crearAdministrador("admin", password);
        } else if (!executor.iniciarSesion("admin", password)) {
            throw new AssertionError("No se pudo iniciar sesión");
        }

        return executor;
    }

    private static String sql(String consulta) {
        return executor.execute(consulta);
    }

    private static void filas(String consulta, String... esperadas) {
        String cuerpo = sql(consulta).lines().skip(2).map(String::strip)
                .reduce("", (a, b) -> a + b + "\n");
        String esperado = esperadas.length == 0 ? "" : String.join("\n", esperadas) + "\n";
        igual(esperado, cuerpo);
    }

    private static void falla(String consulta) {
        try {
            sql(consulta);
        } catch (IllegalArgumentException e) {
            return;
        }
        throw new AssertionError("Debió fallar: " + consulta);
    }

    private static void igual(String esperado, String actual) {
        if (!esperado.equals(actual)) {
            throw new AssertionError("Esperado <" + esperado + "> pero fue <" + actual + ">");
        }
    }
}
