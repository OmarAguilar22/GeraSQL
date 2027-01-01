package com.gerasql.storage;

import com.gerasql.Executor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

// Varias transacciones escribiendo a la vez, y transacciones más grandes que la memoria
public class TransaccionesCheck {

    private static final char[] CLAVE = "secreto-admin".toCharArray();

    private static Executor executor;
    private static Executor.Sesion a;
    private static Executor.Sesion b;

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gerasql");

        try {
            Path db = carpeta.resolve("t.db");
            executor = new Executor(db);
            executor.crearAdministrador("admin", CLAVE);
            a = executor.abrirSesion("admin", CLAVE);
            b = executor.abrirSesion("admin", CLAVE);

            filasDistintas();
            mismaFila();
            clavesUnicas();
            foraneas();
            abrazoMortal();
            paraCambiar();
            estructura();
            grande();
            recorriendo();
            alAzar();
            executor.close();

            comprobarTrasAbrir(db);
            noCabeEnMemoria(carpeta.resolve("g.db"));
        } finally {
            if (executor != null) {
                executor.close();
            }
            try (var archivos = Files.list(carpeta)) {
                for (Path archivo : archivos.toList()) {
                    Files.delete(archivo);
                }
            }
            Files.delete(carpeta);
        }

        System.out.println("OK");
    }

    private static void filasDistintas() throws Exception {

        a.execute("CREATE TABLE t (id SERIAL PRIMARY KEY, n INT UNIQUE, s TEXT)");
        a.execute("INSERT INTO t (n, s) VALUES (10, 'uno'), (20, 'dos'), (30, 'tres')");

        // Están en la misma página, y las dos añaden filas en la misma tabla
        a.execute("BEGIN");
        b.execute("BEGIN");
        a.execute("UPDATE t SET s = 'a', n = 11 WHERE id = 1");
        sinEsperar(b, "UPDATE t SET s = '" + "b".repeat(5000) + "' WHERE id = 2");
        sinEsperar(a, "INSERT INTO t (n, s) VALUES (40, 'de a')");
        sinEsperar(b, "INSERT INTO t (n, s) VALUES (50, 'de b')");
        igual("3", b, "SELECT COUNT(*) FROM t WHERE id <= 3");
        igual("0", b, "SELECT COUNT(*) FROM t WHERE s = 'de a'");
        sinEsperar(b, "DELETE FROM t WHERE id = 3");
        b.execute("UPDATE t SET s = s || 'c' WHERE id = 2");
        a.execute("COMMIT");

        // b ve lo que a confirmó, y conserva lo suyo
        igual("1", b, "SELECT COUNT(*) FROM t WHERE s = 'de a' AND n = 40");
        igual("de b", b, "SELECT s FROM t WHERE n = 50");
        b.execute("UPDATE t SET n = 51 WHERE n = 50");
        igual("1", a, "SELECT COUNT(*) FROM t WHERE id = 3");
        b.execute("COMMIT");

        igual("1 11,2 20,4 40,5 51", a, "SELECT id, n FROM t ORDER BY id");
        igual("5001", a, "SELECT LENGTH(s) FROM t WHERE id = 2");
        revisar("t", "id");
        revisar("t", "n");

        // Un error deshace su instrucción, no lo demás ni lo de la otra
        a.execute("BEGIN");
        a.execute("INSERT INTO t (n, s) VALUES (60, 'x')");
        b.execute("INSERT INTO t (n, s) VALUES (70, 'y')");
        falla("repetido", () -> a.execute("INSERT INTO t (n) VALUES (80), (70)"));
        a.execute("UPDATE t SET s = 'z' WHERE n = 60");
        a.execute("COMMIT");
        igual("60 z,70 y", a, "SELECT n, s FROM t WHERE n >= 60 ORDER BY n");

        a.execute("BEGIN");
        a.execute("DELETE FROM t");
        b.execute("INSERT INTO t (n) VALUES (90)");
        igual("1", a, "SELECT COUNT(*) FROM t");
        a.execute("ROLLBACK");
        igual("7", a, "SELECT COUNT(*) FROM t");
        revisar("t", "n");
    }

    // Quien espera parte del valor que dejó la otra
    private static void mismaFila() throws Exception {

        a.execute("CREATE TABLE c (id INT PRIMARY KEY, saldo INT)");
        a.execute("INSERT INTO c VALUES (1, 100), (2, 100)");

        a.execute("BEGIN");
        a.execute("UPDATE c SET saldo = saldo - 30 WHERE id = 1");
        b.execute("BEGIN");
        b.execute("UPDATE c SET saldo = saldo + 1 WHERE id = 2");
        CompletableFuture<String> espera = esperando(b, "UPDATE c SET saldo = saldo - 5 WHERE id = 1");
        igual("100", executor.abrirSesion("admin", CLAVE), "SELECT saldo FROM c WHERE id = 1");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        b.execute("COMMIT");
        igual("65,101", a, "SELECT saldo FROM c ORDER BY id");

        // Una instrucción suelta también espera, y si la otra se deshace encuentra lo de antes
        a.execute("BEGIN");
        a.execute("DELETE FROM c WHERE id = 1");
        espera = esperando(b, "UPDATE c SET saldo = 0 WHERE id = 1 RETURNING saldo");
        a.execute("ROLLBACK");
        comprobar(espera.get(5, TimeUnit.SECONDS).contains("0"), "debía encontrar la fila");

        // Si al terminar de esperar ya no cumple el WHERE, no se toca
        a.execute("BEGIN");
        a.execute("UPDATE c SET saldo = 7 WHERE id = 1");
        espera = esperando(b, "UPDATE c SET saldo = -1 WHERE saldo = 0");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        igual("7", a, "SELECT saldo FROM c WHERE id = 1");
    }

    private static void clavesUnicas() throws Exception {

        a.execute("BEGIN");
        a.execute("INSERT INTO c VALUES (3, 0)");
        CompletableFuture<String> espera = esperando(b, "INSERT INTO c VALUES (3, 1)");
        a.execute("ROLLBACK");
        espera.get(5, TimeUnit.SECONDS);
        igual("1", a, "SELECT saldo FROM c WHERE id = 3");

        a.execute("BEGIN");
        a.execute("INSERT INTO c VALUES (4, 0)");
        espera = esperando(b, "INSERT INTO c VALUES (4, 1)");
        a.execute("COMMIT");
        fallaEsperando(espera, "repetido");

        // La clave que deja libre otra transacción no lo está hasta que confirma
        a.execute("BEGIN");
        a.execute("UPDATE c SET id = 40 WHERE id = 4");
        espera = esperando(b, "INSERT INTO c VALUES (4, 2)");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        igual("4 2,40 0", a, "SELECT id, saldo FROM c WHERE id >= 4 ORDER BY id");
        revisar("c", "id");
    }

    private static void foraneas() throws Exception {

        a.execute("CREATE TABLE h (c INT REFERENCES c (id), x TEXT)");

        // No se puede borrar aquello a lo que otra apunta, aunque todavía no haya confirmado
        a.execute("BEGIN");
        a.execute("INSERT INTO h VALUES (2, 'hija')");
        sinEsperar(b, "INSERT INTO h VALUES (2, 'otra')");
        sinEsperar(b, "UPDATE c SET saldo = 5 WHERE id = 2");
        CompletableFuture<String> espera = esperando(b, "DELETE FROM c WHERE id = 2");
        a.execute("COMMIT");
        fallaEsperando(espera, "");

        a.execute("BEGIN");
        a.execute("DELETE FROM c WHERE id = 40");
        espera = esperando(b, "INSERT INTO h VALUES (40, 'tarde')");
        a.execute("COMMIT");
        fallaEsperando(espera, "No existe");
        igual("2", a, "SELECT COUNT(*) FROM h");
    }

    private static void abrazoMortal() throws Exception {

        a.execute("BEGIN");
        b.execute("BEGIN");
        a.execute("UPDATE c SET saldo = 1 WHERE id = 1");
        b.execute("UPDATE c SET saldo = 2 WHERE id = 2");
        CompletableFuture<String> espera = esperando(a, "UPDATE c SET saldo = 1 WHERE id = 2");
        long inicio = System.nanoTime();
        falla("se esperaban", () -> b.execute("UPDATE c SET saldo = 2 WHERE id = 1"));
        comprobar(System.nanoTime() - inicio < 2_000_000_000L, "debía notarlo enseguida");
        comprobar(!b.isEnTransaccion(), "la de b se deshizo");
        espera.get(5, TimeUnit.SECONDS);
        a.execute("COMMIT");
        igual("1,1", a, "SELECT saldo FROM c WHERE id <= 2");

        // Quien se cansó de esperar no cuenta como si siguiera esperando
        a.execute("BEGIN");
        a.execute("UPDATE c SET saldo = 3 WHERE id = 1");
        b.execute("BEGIN");
        b.execute("UPDATE c SET saldo = 4 WHERE id = 2");
        falla("ocupada", () -> b.execute("UPDATE c SET saldo = 4 WHERE id = 1"));
        comprobar(b.isEnTransaccion(), "la de b sigue");
        espera = esperando(a, "UPDATE c SET saldo = 3 WHERE id = 2");
        b.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        a.execute("COMMIT");
        igual("3,3", a, "SELECT saldo FROM c WHERE id <= 2");
    }

    private static void paraCambiar() throws Exception {

        a.execute("BEGIN");
        comprobar(a.execute("SELECT saldo FROM c x WHERE x.id = 1 ORDER BY id LIMIT 1 FOR UPDATE").contains("3"), "FOR UPDATE lee");
        sinEsperar(b, "UPDATE c SET saldo = 9 WHERE id = 2");
        sinEsperar(b, "SELECT saldo FROM c WHERE id = 1");
        CompletableFuture<String> espera = esperando(b, "UPDATE c SET saldo = saldo * 2 WHERE id = 1");
        a.execute("UPDATE c SET saldo = 50 WHERE id = 1");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        igual("100", a, "SELECT saldo FROM c WHERE id = 1 FOR UPDATE");
        falla("FOR UPDATE", () -> a.execute("SELECT COUNT(*) FROM c GROUP BY id FOR UPDATE"));
        falla("clave primaria", () -> a.execute("SELECT * FROM c JOIN h ON h.c = c.id FOR UPDATE"));

        // Con varias tablas bloquea las filas de todas
        a.execute("CREATE TABLE d (id INT PRIMARY KEY, c INT, x INT)");
        a.execute("INSERT INTO d VALUES (1, 1, 0), (2, 2, 0), (3, NULL, 0)");
        a.execute("BEGIN");
        igual("1 100,3 NULL", a, "SELECT d.id, k.saldo FROM d LEFT JOIN c k ON k.id = d.c WHERE d.id <> 2 ORDER BY d.id FOR UPDATE");
        sinEsperar(b, "UPDATE d SET x = 1 WHERE id = 2");
        sinEsperar(b, "UPDATE c SET saldo = 9 WHERE id = 2");
        b.execute("BEGIN");
        espera = esperando(b, "UPDATE c SET saldo = saldo + 1 WHERE id = 1");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        b.execute("ROLLBACK");
        a.execute("BEGIN");
        a.execute("SELECT * FROM d JOIN c ON c.id = d.c FOR UPDATE");
        espera = esperando(b, "DELETE FROM d WHERE id = 1");
        a.execute("ROLLBACK");
        espera.get(5, TimeUnit.SECONDS);
    }

    // Cambiar tablas espera a que no haya nadie más escribiendo
    private static void estructura() throws Exception {

        a.execute("BEGIN");
        a.execute("INSERT INTO c VALUES (5, 5)");
        CompletableFuture<String> espera = esperando(b, "ALTER TABLE c ADD COLUMN nota TEXT DEFAULT 'n'");
        a.execute("INSERT INTO c VALUES (6, 6)");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        igual("n,n", a, "SELECT nota FROM c WHERE id IN (5, 6)");

        // Y dentro de una transacción, nadie más escribe hasta que termina
        a.execute("BEGIN");
        a.execute("INSERT INTO c VALUES (7, 7, 'x')");
        a.execute("CREATE TABLE otra (id SERIAL, x INT)");
        a.execute("CREATE FUNCTION doble(x INT) RETURNS INT BEGIN RETURN x * 2; END");
        a.execute("INSERT INTO otra (x) VALUES (doble(4))");
        espera = esperando(b, "INSERT INTO c VALUES (8, 8, 'y')");
        igual("1 8", a, "SELECT * FROM otra");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);

        b.execute("BEGIN");
        b.execute("INSERT INTO otra (x) VALUES (doble(5))");
        b.execute("COMMIT");
        igual("1 8,2 10", b, "SELECT * FROM otra ORDER BY id");

        a.execute("BEGIN");
        a.execute("DROP TABLE otra");
        a.execute("DROP FUNCTION doble");
        a.execute("ROLLBACK");
        igual("1 8,2 10", b, "SELECT * FROM otra ORDER BY id");
        b.execute("BEGIN");
        b.execute("INSERT INTO otra (x) VALUES (doble(6))");
        b.execute("ROLLBACK");
        revisar("c", "id");

        // Un job no espera: lo que está bloqueado queda para la próxima vez
        a.execute("CREATE JOB j SCHEDULE '* * * * *' AS UPDATE c SET saldo = 77 WHERE id = 1");
        a.execute("BEGIN");
        a.execute("UPDATE c SET saldo = 1 WHERE id = 1");
        comprobar(executor.ejecutarJobs(Instant.now().plusSeconds(120)) == 0, "el job debía quedar pendiente");
        a.execute("COMMIT");
        comprobar(executor.ejecutarJobs(Instant.now().plusSeconds(120)) == 1, "el job debía ejecutarse");
        igual("77", a, "SELECT saldo FROM c WHERE id = 1");
        a.execute("DROP JOB j");
    }

    // Al pasar de maxCambios es la única que escribe
    private static void grande() throws Exception {

        int antes = Transaccion.maxCambios;
        Transaccion.maxCambios = 50;

        a.execute("CREATE TABLE m (id SERIAL PRIMARY KEY, n INT)");
        b.execute("BEGIN");
        b.execute("INSERT INTO m (n) VALUES (-1)");
        a.execute("BEGIN");
        a.execute("INSERT INTO m (n) VALUES (-2)");
        CompletableFuture<String> espera = esperando(a, "DO BEGIN FOR i IN 1..200 DO INSERT INTO m (n) VALUES (i); END FOR; END");
        b.execute("COMMIT");
        espera.get(10, TimeUnit.SECONDS);
        espera = esperando(b, "INSERT INTO m (n) VALUES (-3)");
        a.execute("DELETE FROM m WHERE n > 100");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        igual("103 103", a, "SELECT COUNT(*), COUNT(DISTINCT id) FROM m");
        revisar("m", "id");

        Transaccion.maxCambios = antes;
    }

    // Un UPDATE que recorre la tabla busca sus filas antes de tener el turno: lo que cambie mientras tanto también cuenta
    private static void recorriendo() throws Exception {

        a.execute("CREATE TABLE r (id INT PRIMARY KEY, v INT, n INT, s TEXT)");
        a.execute("DO BEGIN FOR i IN 1..3000 DO INSERT INTO r VALUES (i, MOD(i, 10), 0, 'abc'); END FOR; END");

        a.execute("BEGIN");
        a.execute("UPDATE r SET v = 100 WHERE id = 11");
        a.execute("UPDATE r SET v = 1, s = '" + "l".repeat(7000) + "' WHERE id = 12");
        a.execute("DELETE FROM r WHERE id = 21");
        a.execute("DO BEGIN FOR i IN 4001..4200 DO INSERT INTO r VALUES (i, 1, 0, '" + "x".repeat(500) + "'); END FOR; END");
        CompletableFuture<String> espera = esperando(b, "UPDATE r SET n = n + 1 WHERE v + 0 = 1");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        igual("499 499", a, "SELECT COUNT(*), SUM(n) FROM r WHERE v = 1");
        igual("499", a, "SELECT SUM(n) FROM r");

        // También ve los cambios de su propia transacción
        a.execute("BEGIN");
        a.execute("UPDATE r SET v = 50 WHERE id <= 20");
        a.execute("INSERT INTO r VALUES (5000, 50, 0, 'x')");
        a.execute("DELETE FROM r WHERE id = 1");
        a.execute("UPDATE r SET n = 1000 WHERE v + 0 = 50");
        igual("20", a, "SELECT COUNT(*) FROM r WHERE n = 1000");
        a.execute("DELETE FROM r WHERE v + 0 = 50");
        a.execute("ROLLBACK");
        igual("3199 499", a, "SELECT COUNT(*), SUM(n) FROM r");

        // Las filas cambiaron de sitio y de columnas
        a.execute("BEGIN");
        a.execute("ALTER TABLE r ADD COLUMN z INT DEFAULT 5");
        a.execute("ALTER TABLE r DROP COLUMN s");
        espera = esperando(b, "DELETE FROM r WHERE v + 0 = 2");
        a.execute("COMMIT");
        espera.get(5, TimeUnit.SECONDS);
        igual("0 2900 5", a, "SELECT COUNT(CASE WHEN v = 2 THEN 1 END), COUNT(*), MIN(z) FROM r");
        revisar("r", "id");

        // Ningún incremento se pierde, aunque cada fila la cambien todos
        a.execute("UPDATE r SET n = 0");
        List<CompletableFuture<Void>> hilos = new ArrayList<>();

        for (int h = 0; h < 6; h++) {
            int hilo = h;
            Executor.Sesion sesion = executor.abrirSesion("admin", CLAVE);
            hilos.add(CompletableFuture.runAsync(() -> {
                for (int i = 0; i < 20; i++) {
                    sesion.execute("UPDATE r SET n = n + 1 WHERE v + 0 = " + (hilo + i) % 2 * 3);
                    sesion.execute("INSERT INTO r VALUES (" + (10_000 + hilo * 100 + i) + ", 77, 0, 0)");
                    sesion.execute("DELETE FROM r WHERE id + 0 = " + (10_000 + hilo * 100 + i));
                }
            }));
        }

        for (CompletableFuture<Void> hilo : hilos) {
            hilo.get(40, TimeUnit.SECONDS);
        }

        igual("60 60 2900", a, "SELECT MIN(CASE WHEN v IN (0, 3) THEN n END), MAX(n), COUNT(*) FROM r");
        igual("0", a, "SELECT SUM(n) FROM r WHERE v NOT IN (0, 3)");
        revisar("r", "id");
    }

    // Varios clientes mueven saldo entre cuentas, añaden y borran filas, y a veces se arrepienten
    private static void alAzar() throws Exception {

        int cuentas = 20;
        a.execute("CREATE TABLE s (id INT PRIMARY KEY, saldo INT, relleno TEXT)");
        a.execute("CREATE TABLE mov (id SERIAL PRIMARY KEY, cuenta INT REFERENCES s (id), clave INT UNIQUE, cuanto INT)");
        for (int i = 0; i < cuentas; i++) {
            a.execute("INSERT INTO s VALUES (" + i + ", 1000, 'x')");
        }

        AtomicInteger confirmadas = new AtomicInteger();
        AtomicInteger revertidas = new AtomicInteger();
        List<CompletableFuture<Void>> hilos = new ArrayList<>();
        long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);

        for (int h = 0; h < 6; h++) {

            int hilo = h;
            Executor.Sesion sesion = executor.abrirSesion("admin", CLAVE);

            hilos.add(CompletableFuture.runAsync(() -> {

                Random azar = new Random(hilo);

                while (System.nanoTime() < fin) {
                    try {

                        sesion.execute("BEGIN");

                        for (int paso = azar.nextInt(4); paso >= 0; paso--) {

                            int de = azar.nextInt(cuentas);
                            int hacia = azar.nextInt(cuentas);
                            int cuanto = azar.nextInt(20);

                            sesion.execute("UPDATE s SET saldo = saldo - " + cuanto + ", relleno = '"
                                    + "r".repeat(azar.nextInt(900)) + "' WHERE id = " + de);
                            sesion.execute("UPDATE s SET saldo = saldo + " + cuanto + " WHERE id = " + hacia);
                            sesion.execute("INSERT INTO mov (cuenta, clave, cuanto) VALUES (" + de + ", "
                                    + azar.nextInt(100_000) + ", " + -cuanto + "), (" + hacia + ", NULL, " + cuanto + ")");

                            if (azar.nextInt(4) == 0) {
                                sesion.execute("UPDATE mov SET clave = " + azar.nextInt(100_000)
                                        + " WHERE id = (SELECT MAX(id) FROM mov WHERE cuenta = " + de + ")");
                            }
                        }

                        boolean seguir = azar.nextInt(5) > 0;
                        sesion.execute(seguir ? "COMMIT" : "ROLLBACK");
                        (seguir ? confirmadas : revertidas).incrementAndGet();

                    } catch (IllegalArgumentException | IllegalStateException e) {

                        // Un abrazo mortal o una clave repetida
                        comprobar(e.getMessage().contains("se esperaban") || e.getMessage().contains("repetido"), e.toString());
                        revertidas.incrementAndGet();

                        if (sesion.isEnTransaccion()) {
                            sesion.execute("ROLLBACK");
                        }
                    }
                }
            }));
        }

        for (CompletableFuture<Void> hilo : hilos) {
            hilo.get(40, TimeUnit.SECONDS);
        }

        System.out.println(confirmadas + " confirmadas y " + revertidas + " revertidas en 8 s");
        comprobar(confirmadas.get() > 100 && revertidas.get() > 10, "muy pocas transacciones");
        cuadra();
    }

    private static void cuadra() {
        igual("20000", a, "SELECT SUM(saldo) FROM s");
        igual("0", a, "SELECT COUNT(*) FROM s WHERE saldo <> 1000 + (SELECT SUM(cuanto) FROM mov WHERE mov.cuenta = s.id)");
        revisar("s", "id");
        revisar("mov", "id");
        revisar("mov", "clave");
        revisar("mov", "cuenta");
    }

    private static void comprobarTrasAbrir(Path db) throws Exception {
        executor = new Executor(db);
        comprobar(executor.iniciarSesion("admin", CLAVE), "debe abrir");
        a = executor.abrirSesion("admin", CLAVE);
        cuadra();
        revisar("t", "n");
        revisar("m", "id");
        executor.close();
    }

    private static void noCabeEnMemoria(Path db) throws Exception {

        int paginas = Pager.maxSucias;
        int cache = Pager.maxCache;
        Pager.maxSucias = 40;
        Pager.maxCache = 64;

        executor = new Executor(db);
        executor.crearAdministrador("admin", CLAVE);
        a = executor.abrirSesion("admin", CLAVE);
        Path temporal = Path.of(db + "-tmp");

        a.execute("CREATE TABLE g (id INT PRIMARY KEY, n INT, s TEXT)");
        a.execute("CREATE INDEX g_n ON g (n)");
        a.execute("BEGIN");
        a.execute("DO BEGIN FOR i IN 1..4000 DO INSERT INTO g VALUES (i, MOD(i * 7919, 4001), 'NOSEVE' || i || '" + "x".repeat(900) + "'); END FOR; END");
        comprobar(Files.size(temporal) > 3_000_000, "debía usar el archivo temporal");
        comprobar(!new String(Files.readAllBytes(temporal), StandardCharsets.ISO_8859_1).contains("NOSEVE"), "debe ir cifrado");

        // Deshacer una instrucción que tampoco cabe
        String antes = a.execute("SELECT COUNT(*), SUM(n), MAX(s) FROM g");
        falla("repetido", () -> a.execute("DO BEGIN UPDATE g SET s = 'otro' || id, n = n + 1; INSERT INTO g VALUES (1, 1, ''); END"));
        comprobar(a.execute("SELECT COUNT(*), SUM(n), MAX(s) FROM g").equals(antes), "debía quedar como antes");
        a.execute("UPDATE g SET n = n + 5000 WHERE id > 3000");
        a.execute("DELETE FROM g WHERE id <= 500");
        a.execute("COMMIT");
        comprobar(Files.size(temporal) == 0, "el temporal debía quedar vacío");
        igual("3500", a, "SELECT COUNT(*) FROM g");
        revisar("g", "id");
        revisar("g", "n");

        // Un corte justo después de confirmar: el WAL se recupera sin cargarlo entero
        executor.close();
        Path copia = Path.of(db + "2");
        Files.copy(db, copia);
        executor = new Executor(db);
        comprobar(executor.iniciarSesion("admin", CLAVE), "debe abrir");
        a = executor.abrirSesion("admin", CLAVE);
        a.execute("UPDATE g SET s = 'nuevo' || id WHERE id > 2000");
        Files.copy(Path.of(db + "-wal"), Path.of(copia + "-wal"));

        a.execute("BEGIN");
        a.execute("DELETE FROM g");
        a.execute("ROLLBACK");
        igual("3500", a, "SELECT COUNT(*) FROM g");
        executor.close();
        comprobar(!Files.exists(temporal), "el temporal debía borrarse");

        for (Path archivo : List.of(db, copia)) {
            executor = new Executor(archivo);
            comprobar(executor.iniciarSesion("admin", CLAVE), "debe abrir " + archivo);
            a = executor.abrirSesion("admin", CLAVE);
            igual("3500 2000", a, "SELECT COUNT(*), COUNT(CASE WHEN s = 'nuevo' || id THEN 1 END) FROM g");
            revisar("g", "id");
            revisar("g", "n");
            executor.close();
        }

        Pager.maxSucias = paginas;
        Pager.maxCache = cache;
    }

    // Cada fila se encuentra por su índice, y el índice no tiene otras
    private static void revisar(String tabla, String columna) {
        String todas = a.execute("SELECT COUNT(*), SUM(" + columna + ") FROM " + tabla + " WHERE " + columna + " + 0 > -1000000");
        String porIndice = a.execute("SELECT COUNT(*), SUM(" + columna + ") FROM " + tabla + " WHERE " + columna + " > -1000000");
        comprobar(todas.equals(porIndice), "el índice de " + tabla + "." + columna + " no coincide: " + todas + porIndice);
        igual("0", a, "SELECT COUNT(*) FROM " + tabla + " x WHERE x." + columna + " IS NOT NULL AND NOT EXISTS (SELECT 1 FROM "
                + tabla + " y WHERE y." + columna + " = x." + columna + ")");
    }

    // =====================================
    // UTILIDADES
    // =====================================

    private static void igual(String esperado, Executor.Sesion sesion, String consulta) {
        String actual = String.join(",", sesion.execute(consulta).lines().skip(2)
                .map(l -> l.strip().replace('\t', ' ')).toList());
        comprobar(esperado.equals(actual), consulta + ": se esperaba " + esperado + " y llegó " + actual);
    }

    private static CompletableFuture<String> lanzar(Executor.Sesion sesion, String sql) {
        return CompletableFuture.supplyAsync(() -> sesion.execute(sql));
    }

    private static void sinEsperar(Executor.Sesion sesion, String sql) throws Exception {
        lanzar(sesion, sql).get(3, TimeUnit.SECONDS);
    }

    private static CompletableFuture<String> esperando(Executor.Sesion sesion, String sql) throws Exception {

        CompletableFuture<String> resultado = lanzar(sesion, sql);

        try {
            resultado.get(400, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return resultado;
        }

        throw new AssertionError("Debía esperar: " + sql);
    }

    private static void fallaEsperando(CompletableFuture<String> espera, String texto) throws Exception {
        try {
            espera.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            comprobar(e.getCause().getMessage().contains(texto), e.getCause().toString());
            return;
        }
        throw new AssertionError("Debía fallar: " + texto);
    }

    private static void falla(String texto, Runnable accion) {
        try {
            accion.run();
        } catch (RuntimeException e) {
            comprobar(e.getMessage().contains(texto), "se esperaba " + texto + " y fue " + e);
            return;
        }
        throw new AssertionError("Debía fallar: " + texto);
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
