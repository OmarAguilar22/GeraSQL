package com.gerasql;

import com.gerasql.parser.dto.Expression;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

// Consultas en el FROM, WITH, OVER, ON CONFLICT, ILIKE, ::, TO_CHAR, STRING_AGG, SKIP LOCKED y candados. Ejecutar main
public class CompletoCheck {

    private static final char[] CLAVE = "una-clave-de-ana".toCharArray();

    private static Executor executor;

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gerasql");

        try {
            executor = SqlCheck.abrir(carpeta.resolve("prueba.db"));
            sql("CREATE TABLE v (id INT PRIMARY KEY, c TEXT, n INT, d DECIMAL(10,2))");
            sql("INSERT INTO v VALUES (1,'Ana',10,1.50),(2,'Ana',20,2.50),(3,'beto',30,3.50),(4,'beto',30,NULL),(5,NULL,5,0.10)");
            derivadas();
            recursivas();
            ventanas();
            textos();
            conflictos();
            parametros();
            permisos();
            bloqueos();
            candados();
        } finally {
            executor.close();
            try (var archivos = Files.walk(carpeta)) {
                for (Path archivo : archivos.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(archivo);
                }
            }
        }

        System.out.println("OK");
    }

    private static void derivadas() {

        igual("Ana\t30\nbeto\t60", sql("SELECT x.c, x.s FROM (SELECT c, SUM(n) AS s FROM v GROUP BY c) AS x WHERE x.s > 5 ORDER BY c"));
        igual("3", sql("SELECT COUNT(*) FROM (SELECT DISTINCT c FROM v) q"));
        igual("1\n2", sql("SELECT a FROM (SELECT id, n FROM v) AS q (a, b) WHERE b <= 20 AND a < 5 ORDER BY a"));

        // Unida con una tabla por los dos lados, también cuando falta
        igual("1\t30\n2\t30\n3\t60\n4\t60\n5\tNULL",
                sql("SELECT v.id, x.s FROM v LEFT JOIN (SELECT c, SUM(n) AS s FROM v GROUP BY c) x ON x.c = v.c ORDER BY v.id"));
        igual("NULL\t7", sql("SELECT v.id, x.k FROM v RIGHT JOIN (SELECT 7 AS k) x ON x.k = v.id"));

        // LATERAL ve las tablas anteriores; sin él, no
        igual("Ana\t20\nbeto\t30", sql("SELECT g.c, m.n FROM (SELECT DISTINCT c FROM v WHERE c IS NOT NULL) g "
                + "CROSS JOIN LATERAL (SELECT n FROM v WHERE v.c = g.c ORDER BY n DESC LIMIT 1) m ORDER BY g.c"));
        igual("4\tNULL", sql("SELECT v.id, m.id FROM v LEFT JOIN LATERAL (SELECT w.id FROM v w WHERE w.id > v.id + 0 "
                + "AND w.c = v.c LIMIT 1) m ON TRUE WHERE v.id = 4"));
        falla("No existe la columna", "SELECT 1 FROM v CROSS JOIN (SELECT n FROM v w WHERE w.c = v.c) m");
        falla("necesita un nombre", "SELECT 1 FROM (SELECT 1)");

        // Dentro de una subconsulta que depende de la fila
        igual("1", sql("SELECT id FROM v WHERE n < (SELECT MAX(q.n) FROM (SELECT n FROM v w WHERE w.c = v.c OR v.id = 1) q) ORDER BY id"));

        igual("2", sql("WITH a AS (SELECT * FROM v WHERE n > 10), b (k) AS (SELECT id FROM a WHERE c = 'beto') SELECT COUNT(*) FROM b"));
        igual("3\t3\n4\t4", sql("WITH a AS (SELECT id FROM v WHERE c = 'beto') SELECT x.id, y.id FROM a x JOIN a y ON x.id = y.id ORDER BY x.id"));

        // Un WITH tapa a la tabla del mismo nombre, pero no dentro de sí mismo
        igual("1", sql("WITH v AS (SELECT id FROM v WHERE id = 1) SELECT COUNT(*) FROM v"));
        igual("5", sql("SELECT COUNT(*) FROM v"));

        sql("CREATE TABLE w (id INT, c TEXT)");
        sql("WITH a AS (SELECT id, c FROM v) INSERT INTO w SELECT * FROM a WHERE id < 3");
        sql("INSERT INTO w WITH a AS (SELECT id, c FROM v) SELECT * FROM a WHERE id = 3");
        sql("WITH a AS (SELECT 1 AS id) UPDATE w SET c = 'z' WHERE id IN (SELECT id FROM a)");
        sql("WITH a AS (SELECT 2 AS id) DELETE FROM w WHERE id IN (SELECT id FROM a)");
        igual("1\tz\n3\tbeto", sql("SELECT * FROM w ORDER BY id"));
    }

    private static void recursivas() {

        igual("5050", sql("WITH RECURSIVE t (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 100) SELECT SUM(n) FROM t"));

        sql("CREATE TABLE IF NOT EXISTS v (otra INT)");
        igual("5", sql("SELECT COUNT(*) FROM v"));

        sql("CREATE TABLE arbol (id INT PRIMARY KEY, padre INT)");
        sql("INSERT INTO arbol VALUES (1, NULL), (2, 1), (3, 1), (4, 2), (5, 4), (6, NULL)");
        igual("1\t0\n2\t1\n3\t1\n4\t2\n5\t3", sql("WITH RECURSIVE r AS (SELECT id, 0 AS nivel FROM arbol WHERE id = 1 "
                + "UNION ALL SELECT a.id, r.nivel + 1 FROM arbol a JOIN r ON a.padre = r.id) SELECT * FROM r ORDER BY id"));

        // Con UNION, un ciclo termina
        sql("UPDATE arbol SET padre = 5 WHERE id = 1");
        igual("5", sql("WITH RECURSIVE r AS (SELECT 1 AS id UNION SELECT a.id FROM arbol a JOIN r ON a.padre = r.id) SELECT COUNT(*) FROM r"));
        falla("se usa a sí misma", "WITH RECURSIVE r AS (SELECT * FROM r UNION ALL SELECT 1) SELECT * FROM r");
        falla("necesita SELECT", "WITH RECURSIVE r AS (SELECT * FROM r) SELECT * FROM r");
        falla("supera", "WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n FROM r) SELECT COUNT(*) FROM r");
    }

    private static void ventanas() {

        igual("1\t1\t10\n2\t2\t30\n3\t1\t60\n4\t2\t60\n5\t1\t5", sql("SELECT id, ROW_NUMBER() OVER (PARTITION BY c ORDER BY id), "
                + "SUM(n) OVER (PARTITION BY c ORDER BY n) FROM v ORDER BY id"));
        igual("3\t1\t1\n4\t1\t1\n2\t3\t2\n1\t4\t3\n5\t5\t4",
                sql("SELECT id, RANK() OVER (ORDER BY n DESC), DENSE_RANK() OVER (ORDER BY n DESC) FROM v ORDER BY n DESC, id"));
        igual("1\t0\t20\n2\t10\t30\n3\t20\t30\n4\t30\t5\n5\t30\tNULL",
                sql("SELECT id, LAG(n, 1, 0) OVER (ORDER BY id), LEAD(n) OVER (ORDER BY id) FROM v ORDER BY id"));
        igual("5", sql("SELECT COUNT(*) OVER () FROM v ORDER BY id LIMIT 1"));
        igual("2", sql("SELECT id FROM (SELECT id, ROW_NUMBER() OVER (PARTITION BY c ORDER BY n DESC) AS p FROM v) x WHERE p = 1 AND id < 3"));

        // Sobre los grupos
        igual("beto\t60\t1\nAna\t30\t2", sql("SELECT c, SUM(n), RANK() OVER (ORDER BY SUM(n) DESC) FROM v WHERE c IS NOT NULL GROUP BY c ORDER BY SUM(n) DESC"));
        falla("OVER solo", "SELECT id FROM v WHERE ROW_NUMBER() OVER (ORDER BY id) = 1");
        falla("no se puede usar con OVER", "SELECT LOWER(c) OVER () FROM v");
    }

    private static void textos() {

        igual("1\n2", sql("SELECT id FROM v WHERE c ILIKE 'AN%' ORDER BY id"));
        igual("3", sql("SELECT COUNT(*) FROM v WHERE c NOT ILIKE 'AN%' OR c IS NULL"));
        igual("12\t-3\ttrue", sql("SELECT '12'::INT, -3::BIGINT, '2026-01-02'::DATE = DATE '2026-01-02'"));
        igual("Ana,Ana,beto,beto", sql("SELECT STRING_AGG(c, ',') FROM v"));
        igual("beto-Ana", sql("SELECT STRING_AGG(DISTINCT c, '-' ORDER BY c DESC) FROM v"));
        igual("4,3,2,1", sql("SELECT STRING_AGG(id::TEXT, ',' ORDER BY id DESC) FROM v WHERE c IS NOT NULL"));
        igual("NULL", sql("SELECT STRING_AGG(c, ',') FROM v WHERE id > 90"));

        // Los resultados son los de PostgreSQL
        igual("2026-03-07 14:05:09|07/03/26 02 PM|Sat Mar|7-3|March    |2026-Q1",
                sql("SELECT TO_CHAR(x.t, 'YYYY-MM-DD HH24:MI:SS') || '|' || TO_CHAR(x.t, 'dd/mm/yy HH12 AM') || '|' || TO_CHAR(x.t, 'Dy Mon') "
                        + "|| '|' || TO_CHAR(x.t, 'FMDD-FMMM') || '|' || TO_CHAR(x.t, 'Month') || '|' || TO_CHAR(x.t, 'YYYY-\"Q\"Q') "
                        + "FROM (SELECT TIMESTAMP '2026-03-07 14:05:09' AS t) x"));
        igual("[  1,234.50]", sql("SELECT '[' || TO_CHAR(1234.5, '99,999.00') || ']'"));
        igual("[-1,234.5]", sql("SELECT '[' || TO_CHAR(-1234.5, 'FM99,999.99') || ']'"));
        igual("[007][ ##][ .50][0.50]", sql("SELECT '[' || TO_CHAR(7, 'FM000') || '][' || TO_CHAR(123, '99') || '][' || TO_CHAR(0.5, '.99') "
                + "|| '][' || TO_CHAR(0.5, 'FM990.00') || ']'"));
        igual("true\ttrue\ttrue", sql("SELECT DATE_TRUNC('month', x.t) = TIMESTAMP '2026-03-01 00:00:00', "
                + "DATE_TRUNC('week', x.t) = TIMESTAMP '2026-03-02 00:00:00', DATE_TRUNC('hour', x.t) = TIMESTAMP '2026-03-07 14:00:00' "
                + "FROM (SELECT TIMESTAMP '2026-03-07 14:05:09' AS t) x"));
        falla("DATE_TRUNC no admite", "SELECT DATE_TRUNC('siglo', CURRENT_DATE)");
    }

    private static void conflictos() {

        sql("CREATE TABLE s (id INT PRIMARY KEY, k TEXT UNIQUE, n INT CHECK (n < 100))");
        sql("INSERT INTO s VALUES (1, 'a', 1), (2, 'b', 2)");

        igual("3", sql("INSERT INTO s VALUES (1, 'x', 9), (3, 'c', 3) ON CONFLICT DO NOTHING RETURNING id"));
        igual("3", sql("INSERT INTO s VALUES (3, 'c', 3) ON CONFLICT (id) DO UPDATE SET n = s.n RETURNING n"));
        igual("1\t11\n4\t4", sql("INSERT INTO s VALUES (1, 'a', 10), (4, 'd', 4) ON CONFLICT (id) DO UPDATE SET n = s.n + EXCLUDED.n RETURNING id, n"));

        // El WHERE no se cumple: se queda como estaba
        igual("", sql("INSERT INTO s VALUES (1, 'a', 50) ON CONFLICT (id) DO UPDATE SET n = EXCLUDED.n WHERE s.n > 90 RETURNING id"));

        // Choca con otra clave que la indicada, y los CHECK siguen valiendo
        falla("", "INSERT INTO s VALUES (9, 'a', 1) ON CONFLICT (id) DO NOTHING");
        falla("CHECK", "INSERT INTO s VALUES (1, 'a', 95) ON CONFLICT (id) DO UPDATE SET n = s.n + EXCLUDED.n");
        falla("dos veces", "INSERT INTO s VALUES (1, 'a', 1), (1, 'a', 1) ON CONFLICT (id) DO UPDATE SET n = 1");
        falla("dos veces", "INSERT INTO s VALUES (8, 'h', 1), (8, 'h', 1) ON CONFLICT (id) DO UPDATE SET n = 1");
        falla("clave primaria o única", "INSERT INTO s VALUES (1, 'a', 1) ON CONFLICT (n) DO NOTHING");
        igual("1\ta\t11\n2\tb\t2\n3\tc\t3\n4\td\t4", sql("SELECT * FROM s ORDER BY id"));
    }

    // Lo que envían los programas hechos para PostgreSQL
    private static void parametros() {

        igual("2", sql("SELECT /* uno; 'dos */ \"id\" \nFROM \"v\" AS \"x\" WHERE \"x\".\"n\" = 20"));
        igual("a'b\\c d", sql("SELECT E'a\\'b\\\\c' || ' d'"));
        falla("comillas dobles", "SELECT 1 AS \"con espacio\"");
        falla("comillas dobles", "SELECT 1 AS \"order\"");
        falla("sin cerrar", "SELECT 1 /* x");
        falla("Falta el valor de $1", "SELECT $1");

        igual("2", con("SELECT id FROM v WHERE n = $1 AND c = $2", "20", "Ana"));
        igual("1\n2", con("SELECT id FROM v WHERE n BETWEEN $1 AND $2 AND id IN ($3, $4) ORDER BY id LIMIT $5", "1", "25", "1", "2", "9"));
        igual("21\t2026-01-03", con("SELECT n + $1, DATE '2026-01-01' + $2 FROM v WHERE id = $3", "1", "2", "2"));
        igual("7", con("SELECT ABS($1)", "-7"));
        igual("5", con("SELECT COUNT(*) FROM v LIMIT $1", (String) null));
        falla("No se puede convertir", () -> con("SELECT id FROM v WHERE n = $1", "1 OR 1=1"));

        sql("CREATE TABLE pa (id SERIAL PRIMARY KEY, n INT DEFAULT 9, t TEXT, f TIMESTAMPTZ, b BOOL)");
        igual("1\t5\t5\ttrue", con("INSERT INTO pa (id, n, t, f, b) VALUES (DEFAULT, $1, $1, $2, $3) RETURNING id, n, t, b",
                "5", "2026-01-01 00:00:00.000 +00:00", "t"));
        igual("2\t9\tNULL", sql("INSERT INTO pa VALUES (DEFAULT, DEFAULT, DEFAULT, NULL, NULL) RETURNING id, n, t"));
        igual("6", con("UPDATE pa SET n = $1, t = $2 WHERE id = $3 RETURNING n", "6", null, "1"));
        igual("1", con("SELECT COUNT(*) FROM pa WHERE t IS NULL AND n < $1", "9"));
    }

    private static String con(String consulta, String... valores) {
        StringBuilder salida = new StringBuilder();
        try (Executor.Sesion sesion = admin()) {
            sesion.execute(consulta, null, Arrays.stream(valores).map(v -> new Expression.Literal(v, true)).toList(), salida::append);
        }
        return limpiar(salida.toString());
    }

    private static void permisos() {

        sql("CREATE USER ana PASSWORD '" + new String(CLAVE) + "'");
        sql("GRANT INSERT ON s TO ana");

        try (Executor.Sesion ana = executor.abrirSesion("ana", CLAVE.clone())) {
            for (String texto : List.of(
                    "SELECT * FROM (SELECT * FROM s) x",
                    "WITH a AS (SELECT * FROM s) SELECT 1 FROM a",
                    "SELECT x.n FROM (SELECT 1 AS q) y CROSS JOIN LATERAL (SELECT n FROM s) x",
                    "INSERT INTO s VALUES (1, 'a', 1) ON CONFLICT (id) DO UPDATE SET n = 5")) {
                falla("permiso", () -> ana.execute(texto, parte -> { }));
            }

            sql("GRANT SELECT ON s TO ana");
            falla("permiso", () -> ana.execute("SELECT * FROM s FOR UPDATE SKIP LOCKED", parte -> { }));
            falla("permiso", () -> ana.execute("SELECT * FROM (SELECT * FROM s FOR UPDATE) x", parte -> { }));
        }
    }

    private static void bloqueos() {

        sql("CREATE TABLE cola (id INT PRIMARY KEY, listo BOOL)");
        sql("INSERT INTO cola VALUES (1, FALSE), (2, FALSE), (3, FALSE)");

        String tomar = "SELECT id FROM cola WHERE listo = FALSE ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED";

        try (Executor.Sesion a = admin(); Executor.Sesion b = admin(); Executor.Sesion c = admin()) {

            a.execute("BEGIN", parte -> { });
            b.execute("BEGIN", parte -> { });
            igual("1", en(a, tomar));
            igual("2", en(b, tomar));

            // Cada uno solo bloquea la suya
            igual("3", en(c, tomar));
            igual("3", en(c, "UPDATE cola SET listo = TRUE WHERE id = (SELECT id FROM cola WHERE listo = FALSE ORDER BY id LIMIT 1 "
                    + "FOR UPDATE SKIP LOCKED) RETURNING id"));
            falla("bloqueada", () -> en(c, "SELECT * FROM cola WHERE id = 1 FOR UPDATE NOWAIT"));

            en(a, "UPDATE cola SET listo = TRUE WHERE id = 1");
            en(a, "COMMIT");
            en(b, "ROLLBACK");
            igual("2", en(c, tomar));
        }
    }

    private static void candados() throws Exception {

        try (Executor.Sesion a = admin(); Executor.Sesion b = admin()) {

            en(a, "SELECT PG_ADVISORY_LOCK(7)");
            igual("false", en(b, "SELECT pg_try_advisory_lock(7)"));
            igual("true", en(b, "SELECT pg_try_advisory_lock(8)"));
            igual("false", en(b, "SELECT pg_advisory_unlock(7)"));

            // Quien espera sigue en cuanto se suelta
            CompletableFuture<Void> espera = CompletableFuture.runAsync(() -> en(b, "SELECT pg_advisory_lock(7)"));
            Thread.sleep(200);
            igual("false", String.valueOf(espera.isDone()));
            igual("true", en(a, "SELECT pg_advisory_unlock(7)"));
            espera.get(5, TimeUnit.SECONDS);
            igual("false", en(a, "SELECT pg_try_advisory_lock(7)"));

            // El de la transacción dura lo que ella, aunque no cambie nada
            en(a, "BEGIN");
            en(a, "SELECT pg_advisory_xact_lock(9)");
            en(a, "SELECT 1");
            igual("false", en(b, "SELECT pg_try_advisory_xact_lock(9)"));
            en(a, "COMMIT");
            igual("true", en(b, "SELECT pg_try_advisory_xact_lock(9)"));
            igual("true", en(a, "SELECT pg_try_advisory_xact_lock(9)"));
        }

        // Al cerrar la sesión se sueltan todos
        igual("true", sql("SELECT pg_try_advisory_xact_lock(7)"));
    }

    private static Executor.Sesion admin() {
        return executor.abrirSesion("ADMIN", "secreto-admin".toCharArray());
    }

    // Solo los valores, sin encabezado ni el recuento final
    private static String en(Executor.Sesion sesion, String texto) {
        StringBuilder salida = new StringBuilder();
        sesion.execute(texto, salida::append);
        return limpiar(salida.toString());
    }

    // Las dos primeras líneas son los nombres de las columnas y una raya
    private static String limpiar(String salida) {
        return salida.lines().skip(2).map(linea -> linea.replaceFirst("\t$", "")).collect(Collectors.joining("\n")).stripTrailing();
    }

    private static String sql(String consulta) {
        return limpiar(executor.execute(consulta));
    }

    private static void falla(String error, String consulta) {
        falla(error, () -> sql(consulta));
    }

    private static void falla(String error, Runnable accion) {
        try {
            accion.run();
        } catch (RuntimeException e) {
            if (!String.valueOf(e.getMessage()).contains(error)) {
                throw new AssertionError("Otro error", e);
            }
            return;
        }
        throw new AssertionError("Debió fallar con: " + error);
    }

    private static void igual(String esperado, String actual) {
        if (!actual.equals(esperado)) {
            throw new AssertionError("Esperado:\n" + esperado + "\nRecibido:\n" + actual);
        }
    }
}
