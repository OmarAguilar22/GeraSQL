package com.gerasql;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

// Fechas y zonas horarias, JSON, UUID, BLOB, otros idiomas y elección de índices. Ejecutar main
public class TiposCheck {

    private static Executor executor;

    public static void main(String[] args) throws Exception {

        Path archivo = Files.createTempFile("gerasql", ".db");

        try {
            executor = SqlCheck.abrir(archivo);
            sql("SET TIME ZONE 'UTC'");
            fechas();
            zonas();
            json();
            otros();
            idiomas();
            planes();
            numeros();
            like();
            joins();
            cifrado();

            // Todo se lee igual al volver a abrir
            String antes = sql("SELECT * FROM todo");
            executor.close();
            executor = SqlCheck.abrir(archivo);
            sql("SET TIME ZONE 'UTC'");
            comprobar(sql("SELECT * FROM todo").equals(antes), "cambió al volver a abrir");
        } finally {
            executor.close();
            Files.delete(archivo);
            Files.deleteIfExists(Path.of(archivo + "-log1"));
        }

        System.out.println("OK");
    }

    private static void fechas() {

        sql("CREATE TABLE f (id INT PRIMARY KEY, d DATE, t TIMESTAMP)");
        sql("CREATE INDEX por_fecha ON f (d)");
        sql("INSERT INTO f VALUES (1, '2024-02-29', '2024-02-29 13:45:10.5')");
        sql("INSERT INTO f VALUES (2, DATE '1969-12-31', TIMESTAMP '1969-12-31 23:59:59')");
        sql("INSERT INTO f VALUES (3, NULL, NULL)");

        filas("SELECT d, t FROM f WHERE id = 1", "2024-02-29\t2024-02-29 13:45:10.5");
        filas("SELECT id FROM f WHERE d > '1970-01-01'", "1");
        filas("SELECT id FROM f WHERE '1970-01-01' > d", "2");
        filas("SELECT id FROM f ORDER BY d", "3", "2", "1");
        filas("SELECT d + 1, d - 60, d - DATE '2024-01-01' FROM f WHERE id = 1", "2024-03-01\t2023-12-31\t59");
        filas("SELECT CAST(t AS DATE) FROM f WHERE id = 2", "1969-12-31");
        filas("SELECT MAX(d), MIN(d), COUNT(d) FROM f", "2024-02-29\t1969-12-31\t2");
        filas("SELECT id FROM f WHERE d = CURRENT_DATE");

        sql("UPDATE f SET d = '2025-01-01' WHERE id = 3");
        filas("SELECT id FROM f WHERE d IN ('2025-01-01', '2024-02-29') ORDER BY id", "1", "3");

        falla("INSERT INTO f VALUES (4, '2023-02-29', NULL)");
        falla("INSERT INTO f VALUES (4, 'ayer', NULL)");
        falla("INSERT INTO f VALUES (4, 20240101, NULL)");
        falla("SELECT * FROM f WHERE d = 5");
        falla("SELECT d + d FROM f");
        falla("INSERT INTO f VALUES (4, NULL, '2024-01-01 10:00:00+02:00')");
    }

    private static void zonas() {

        sql("CREATE TABLE z (id INT, m TIMESTAMP WITH TIME ZONE)");
        sql("INSERT INTO z VALUES (1, '2024-07-01 12:00:00')");
        sql("INSERT INTO z VALUES (2, '2024-07-01 12:00:00-06:00')");
        sql("INSERT INTO z VALUES (3, '2024-07-01 12:00:00 Europe/Madrid')");
        filas("SELECT m FROM z ORDER BY m", "2024-07-01 10:00:00+00:00", "2024-07-01 12:00:00+00:00", "2024-07-01 18:00:00+00:00");

        // El momento es el mismo, cambia cómo se muestra
        sql("SET TIME ZONE 'America/Mexico_City'");
        filas("SELECT m FROM z WHERE id = 1", "2024-07-01 06:00:00-06:00");
        filas("SELECT id FROM z WHERE m = '2024-07-01 06:00:00'", "1");
        filas("SELECT m AT TIME ZONE 'Asia/Tokyo' FROM z WHERE id = 1", "2024-07-01 21:00:00");
        filas("SELECT TIMESTAMP '2024-01-15 12:00:00' AT TIME ZONE 'Europe/Madrid'", "2024-01-15 05:00:00-06:00");
        filas("SELECT COUNT(*) FROM z WHERE m < NOW()", "3");

        falla("SET TIME ZONE 'Luna/Tranquilidad'");
        falla("INSERT INTO z VALUES (4, '2024-07-01 12:00:00 Luna/Mar')");

        // Cada sesión tiene la suya
        Conexion otra = executor.abrirSesion("admin", "secreto-admin".toCharArray());
        otra.execute("SET TIME ZONE 'Asia/Tokyo'");
        comprobar(otra.execute("SELECT m FROM z WHERE id = 1").contains("21:00:00+09:00"), "zona de la otra sesión");
        filas("SELECT m FROM z WHERE id = 1", "2024-07-01 06:00:00-06:00");
        sql("SET TIME ZONE 'UTC'");
    }

    private static void json() {

        sql("CREATE TABLE j (id INT PRIMARY KEY, datos JSON)");
        sql("INSERT INTO j VALUES (1, '{\"nombre\": \"José\", \"edad\": 30, \"tags\": [\"a\", {\"b\": null}], \"activo\": true}')");
        sql("INSERT INTO j VALUES (2, JSON '{\"edad\":5,\"nombre\":\"O''Hara \\u00f1\"}')");
        sql("INSERT INTO j VALUES (3, '[1, 2.50, -3e2]')");

        filas("SELECT datos ->> 'nombre' FROM j ORDER BY id", "José", "O'Hara ñ", "NULL");
        filas("SELECT datos -> 'tags' -> 1 FROM j WHERE id = 1", "{\"b\":null}");
        filas("SELECT id FROM j WHERE CAST(datos ->> 'edad' AS INT) > 10", "1");
        filas("SELECT datos ->> -1 FROM j WHERE id = 3", "-3e2");

        // El orden de los campos y los espacios no cuentan
        filas("SELECT id FROM j WHERE datos = '{\"nombre\":\"O''Hara ñ\",   \"edad\":5}'", "2");

        for (String malo : new String[]{"{", "{\"a\":}", "[1,]", "{'a':1}", "nada", "[1] 2", "", "\"\\q\"", "01"}) {
            falla("INSERT INTO j VALUES (9, '" + malo.replace("'", "''") + "')");
        }

        falla("INSERT INTO j VALUES (9, '" + "[".repeat(100_000) + "')");
        falla("CREATE INDEX no ON j (datos)");
        falla("SELECT id -> 'x' FROM j");
    }

    private static void otros() {

        String uuid = "123e4567-e89b-12d3-a456-426614174000";

        sql("CREATE TABLE todo (id UUID PRIMARY KEY, b BLOB, ok BOOLEAN, m TIMESTAMPTZ, d DATE, j JSON, s TEXT)");
        sql("INSERT INTO todo VALUES ('" + uuid.toUpperCase() + "', X'00ff10', TRUE, NOW(), CURRENT_DATE, '{}', 'l''été')");
        sql("INSERT INTO todo (id, ok) VALUES (GEN_RANDOM_UUID(), FALSE)");

        filas("SELECT id, b, ok, s FROM todo WHERE id = '" + uuid + "'", uuid + "\t\\x00ff10\ttrue\tl'été");
        filas("SELECT LENGTH(b) FROM todo WHERE b = '\\x00FF10'", "3");
        filas("SELECT COUNT(*) FROM todo WHERE ok = TRUE", "1");
        falla("INSERT INTO todo (id) VALUES ('" + uuid + "')");
        falla("INSERT INTO todo (id) VALUES ('1-2-3-4-5')");
        falla("INSERT INTO todo (id, b) VALUES (GEN_RANDOM_UUID(), X'0')");
        falla("INSERT INTO todo (id, ok) VALUES (GEN_RANDOM_UUID(), 'quizá')");
        falla("CREATE FUNCTION upper(x TEXT) RETURNS TEXT AS BEGIN RETURN x; END");

        // También en parámetros, variables y valores devueltos
        sql("CREATE FUNCTION vence(desde DATE, dias INT) RETURNS DATE AS BEGIN DECLARE r DATE = desde + dias; RETURN r; END");
        filas("SELECT vence('2024-12-30', 5)", "2025-01-04");
        falla("SELECT vence('mañana', 5)");

        // Los nombres de los tipos siguen sirviendo como columnas
        sql("CREATE TABLE nombres (date INT, json TEXT, zone INT, x INT)");
        sql("INSERT INTO nombres (date, json, zone, x) VALUES (1, 'a', 2, 3)");
        filas("SELECT date, json, zone, x FROM nombres WHERE date = 1", "1\ta\t2\t3");
    }

    private static void idiomas() {

        sql("CREATE TABLE año_日本 (número INT PRIMARY KEY, имя TEXT)");
        String[] textos = {"zorro", "ñandú", "nube", "árbol", "Avión", "日本語", "Привет", "😀🎉", "العربية"};

        for (int i = 0; i < textos.length; i++) {
            sql("INSERT INTO año_日本 VALUES (" + i + ", '" + textos[i] + "')");
        }

        for (String texto : textos) {
            filas("SELECT имя FROM año_日本 WHERE имя = '" + texto + "'", texto);
        }

        filas("SELECT имя FROM año_日本 WHERE número < 5 ORDER BY имя COLLATE 'es'", "árbol", "Avión", "nube", "ñandú", "zorro");
        filas("SELECT UPPER(имя), LENGTH(имя), UNACCENT(имя) FROM año_日本 WHERE número = 1", "ÑANDÚ\t5\tnandu");
        filas("SELECT LENGTH(имя) FROM año_日本 WHERE número = 7", "2");
        falla("SELECT имя FROM año_日本 ORDER BY имя COLLATE 'no es un idioma'");
    }

    private static void numeros() {

        sql("CREATE TABLE n (id INT PRIMARY KEY, p DECIMAL(10,2), f FLOAT, libre NUMERIC)");
        sql("CREATE INDEX por_p ON n (p)");
        sql("CREATE INDEX por_f ON n (f)");
        sql("CREATE INDEX por_libre ON n (libre)");
        sql("INSERT INTO n VALUES (1, 19.995, 1.5e3, 12345678901234567890.123456789)");
        sql("INSERT INTO n VALUES (2, 5, 2, -0.1)");
        sql("INSERT INTO n VALUES (3, -7.5, -1e-3, 1.0)");
        sql("INSERT INTO n VALUES (4, NULL, NULL, NULL)");

        filas("SELECT p, f, libre FROM n WHERE id < 4 ORDER BY id",
                "20.00\t1500.0\t12345678901234567890.123456789", "5.00\t2.0\t-0.1", "-7.50\t-0.001\t1.0");
        filas("SELECT 0.1 + 0.2, 10.00 / 4, 10.00 / 3, 1.50 * 2, -2.5, 7 / 2, 7 / 2.0", "0.3\t2.50\t3.3333333333333333\t3.00\t-2.5\t3\t3.5");
        filas("SELECT SUM(p), AVG(p), MAX(p), SUM(f) FROM n", "17.50\t5.8333333333333333\t20.00\t1501.999");
        filas("SELECT CAST(2.5 AS INT), CAST(-2.5 AS INT), CAST('3.14159' AS DECIMAL(5,2)), CAST(1.5 AS FLOAT)", "3\t-3\t3.14\t1.5");
        filas("SELECT 3000000000 + 1", "3000000001");

        // Tipos numéricos distintos se comparan por su valor, con índice o sin él
        filas("SELECT id FROM n WHERE p = 5", "2");
        filas("SELECT id FROM n WHERE id = 2.0", "2");
        filas("SELECT id FROM n WHERE id > 2.5 ORDER BY id", "3", "4");
        filas("SELECT id FROM n WHERE libre = 1.000", "3");
        filas("SELECT id FROM n WHERE p IN (5, 20.0) ORDER BY id", "1", "2");
        filas("SELECT id FROM n WHERE id IN (SELECT libre FROM n)", "1");
        filas("SELECT a.id FROM n a JOIN n b ON a.id = b.libre", "1");
        filas("SELECT a.id FROM n a JOIN n b ON a.libre = b.id", "3");

        sql("CREATE TABLE g (v DECIMAL)");
        for (String v : new String[]{"1.0", "1.00", "1", "2"}) {
            sql("INSERT INTO g VALUES (" + v + ")");
        }
        filas("SELECT COUNT(*) FROM g GROUP BY v ORDER BY v", "3", "1");

        sql("CREATE TABLE u (v DECIMAL UNIQUE)");
        sql("INSERT INTO u VALUES (1.0)");
        falla("INSERT INTO u VALUES (1.00)");

        // El índice ordena igual que la comparación
        Random azar = new Random(2);
        sql("CREATE TABLE o (id INT PRIMARY KEY, d DECIMAL, f FLOAT)");
        sql("CREATE INDEX o_d ON o (d)");
        sql("CREATE INDEX o_f ON o (f)");
        for (int i = 0; i < 400; i++) {
            BigDecimal d = new BigDecimal(new BigInteger(1 + azar.nextInt(90), azar), azar.nextInt(12));
            String signo = azar.nextBoolean() ? "-" : "";
            String real = String.valueOf(d.doubleValue());
            sql("INSERT INTO o VALUES (" + i + ", " + signo + d.toPlainString() + ", "
                    + signo + real + (real.contains("E") ? "" : "e0") + ")");
        }
        for (String columna : new String[]{"d", "f"}) {
            for (String corte : new String[]{"0", "-3.5", "1000000", "12345678901.5"}) {
                plan("SELECT * FROM o WHERE " + columna + " > 5 AND " + columna + " < 6", "índice o_" + columna);
                String conIndice = sql("SELECT id FROM o WHERE " + columna + " > " + corte + " AND " + columna + " < 1e25 ORDER BY id");
                String sin = sql("SELECT id FROM o WHERE " + columna + " + 0 > " + corte + " AND " + columna + " + 0 < 1e25 ORDER BY id");
                comprobar(conIndice.equals(sin), columna + " > " + corte);
            }
            comprobar(sql("SELECT " + columna + " FROM o ORDER BY " + columna + " LIMIT 400")
                    .equals(sql("SELECT " + columna + " FROM o ORDER BY " + columna)), "orden de " + columna);
        }

        falla("INSERT INTO n (id, p) VALUES (9, 123456789.00)");
        falla("INSERT INTO n (id, p) VALUES (9, '5')");
        falla("INSERT INTO n (id) VALUES (9.0)");
        falla("INSERT INTO n (id) VALUES (3000000000)");
        falla("SELECT 1.0 / 0");
        falla("SELECT 1e0 / 0");
        falla("SELECT 1e308 * 10");
        falla("SELECT CAST('1e999999999' AS DECIMAL)");
        falla("SELECT CAST('NaN' AS FLOAT)");
        falla("CREATE TABLE mal (x DECIMAL(39,2))");
        falla("CREATE TABLE mal (x DECIMAL(3,4))");
        filas("SELECT CAST('1e-999999999' AS DECIMAL)", "0." + "0".repeat(38));

        sql("CREATE FUNCTION iva(x DECIMAL(10,2)) RETURNS DECIMAL(10,2) AS BEGIN RETURN x * 0.16; END");
        filas("SELECT iva(99.99) + 0", "16.00");
    }

    private static void like() {

        sql("CREATE TABLE k (id INT PRIMARY KEY, s TEXT)");
        String[] textos = {"camión", "camino", "100%", "100 pesos", "a_b", "axb", "😀z", "", "abcabcabd"};
        for (int i = 0; i < textos.length; i++) {
            sql("INSERT INTO k VALUES (" + i + ", '" + textos[i] + "')");
        }
        sql("INSERT INTO k VALUES (99, NULL)");

        String[][] casos = {{"cam%", "0", "1"}, {"%ó_", "0"}, {"100\\%", "2"}, {"100%", "2", "3"}, {"a_b", "4", "5"},
                {"a\\_b", "4"}, {"_z", "6"}, {"", "7"}, {"%abd", "8"}, {"%bca%bd%", "8"}, {"CAM%"}, {"camin", }, {"_"}};

        for (String[] caso : casos) {
            filas("SELECT id FROM k WHERE s LIKE '" + caso[0] + "' ORDER BY id", Arrays.copyOfRange(caso, 1, caso.length));
        }

        filas("SELECT COUNT(*) FROM k WHERE s LIKE '%'", "9");
        likeConIndice();
        filas("SELECT COUNT(*) FROM k WHERE s NOT LIKE 'cam%'", "7");
        filas("SELECT id FROM k WHERE LOWER(UNACCENT(s)) LIKE LOWER('CAMION')", "0");
        falla("SELECT id FROM k WHERE id LIKE '1%'");
    }

    private static void joins() {

        sql("CREATE TABLE ja (id INT PRIMARY KEY, x INT)");
        sql("CREATE TABLE jb (id INT PRIMARY KEY, a INT)");
        sql("CREATE TABLE jc (id INT PRIMARY KEY, b INT)");
        for (String f : new String[]{"ja VALUES (1, 5)", "ja VALUES (2, 6)", "ja VALUES (3, 7)",
                "jb VALUES (10, 1)", "jb VALUES (11, 1)", "jb VALUES (12, 9)", "jb VALUES (13, NULL)",
                "jc VALUES (20, 10)", "jc VALUES (21, 99)"}) {
            sql("INSERT INTO " + f);
        }

        filas("SELECT ja.id, jb.id FROM ja RIGHT JOIN jb ON jb.a = ja.id ORDER BY jb.id",
                "1\t10", "1\t11", "NULL\t12", "NULL\t13");
        filas("SELECT ja.id, jb.id FROM ja FULL OUTER JOIN jb ON jb.a = ja.id ORDER BY ja.id, jb.id",
                "NULL\t12", "NULL\t13", "1\t10", "1\t11", "2\tNULL", "3\tNULL");
        filas("SELECT * FROM ja RIGHT JOIN jb ON jb.a = ja.id WHERE jb.id = 12", "NULL\tNULL\t12\t9");

        // Filtrar la izquierda no hace que la derecha parezca sin coincidencia
        filas("SELECT jb.id FROM ja RIGHT JOIN jb ON jb.a = ja.id WHERE ja.x IS NULL ORDER BY jb.id", "12", "13");
        filas("SELECT jb.id FROM ja FULL JOIN jb ON jb.a = ja.id WHERE ja.id = 2", "NULL");

        // Tres tablas
        filas("SELECT ja.id, jb.id, jc.id FROM ja RIGHT JOIN jb ON jb.a = ja.id FULL JOIN jc ON jc.b = jb.id ORDER BY jb.id, jc.id",
                "NULL\tNULL\t21", "1\t10\t20", "1\t11\tNULL", "NULL\t12\tNULL", "NULL\t13\tNULL");
        filas("SELECT ja.id, jb.id, jc.id FROM ja FULL JOIN jb ON jb.a = ja.id JOIN jc ON jc.b = jb.id", "1\t10\t20");
        filas("SELECT COUNT(*), COUNT(ja.id) FROM ja FULL JOIN jb ON jb.a = ja.id", "6\t4");
        filas("SELECT COUNT(*) FROM ja FULL JOIN jb ON 1 = 2", "7");
        filas("SELECT jb.id FROM ja RIGHT JOIN jb ON jb.a = ja.id ORDER BY jb.id LIMIT 2 OFFSET 1", "11", "12");
        filas("SELECT id FROM jc WHERE EXISTS (SELECT 1 FROM ja RIGHT JOIN jb ON jb.a = ja.id WHERE jb.id = jc.b)", "20");
    }

    private static void cifrado() {

        String[] par = sql("SELECT GEN_KEY_PAIR()").split("\"");
        String privada = par[3];
        String publica = par[7];
        String otra = sql("SELECT GEN_KEY_PAIR() ->> 'privada'").lines().skip(2).findFirst().orElseThrow().strip();

        sql("CREATE TABLE s (id INT PRIMARY KEY, tarjeta BLOB)");
        sql("INSERT INTO s VALUES (1, ENCRYPT('4111 ñ 😀', '" + publica + "'))");
        sql("INSERT INTO s VALUES (2, ENCRYPT('4111 ñ 😀', '" + publica + "'))");
        sql("INSERT INTO s VALUES (3, ENCRYPT('', '" + publica + "'))");
        sql("INSERT INTO s VALUES (4, ENCRYPT(NULL, '" + publica + "'))");

        filas("SELECT DECRYPT(tarjeta, '" + privada + "') FROM s ORDER BY id", "4111 ñ 😀", "4111 ñ 😀", "", "NULL");
        filas("SELECT COUNT(*) FROM s a JOIN s b ON a.tarjeta = b.tarjeta WHERE a.id < b.id", "0");
        falla("SELECT DECRYPT(tarjeta, '" + otra + "') FROM s WHERE id = 1");
        falla("SELECT DECRYPT(tarjeta, '" + publica + "') FROM s WHERE id = 1");
        falla("SELECT DECRYPT(X'0102', '" + privada + "')");
        falla("SELECT ENCRYPT('x', '" + privada + "')");
        falla("SELECT ENCRYPT('x', 'nada')");

        // Cambiar cualquier byte se detecta
        String cifrado = sql("SELECT tarjeta FROM s WHERE id = 1").lines().skip(2).findFirst().orElseThrow().strip().substring(2);
        for (int i = 0; i < cifrado.length(); i += 9) {
            char cambiado = cifrado.charAt(i) == '0' ? '1' : '0';
            falla("SELECT DECRYPT(X'" + cifrado.substring(0, i) + cambiado + cifrado.substring(i + 1) + "', '" + privada + "')");
        }
    }

    // Lo que elige el planificador, y que da lo mismo que recorrer la tabla
    private static void planes() {

        sql("CREATE TABLE v (id INT PRIMARY KEY, cliente INT, total INT, s TEXT)");
        sql("CREATE TABLE cl (id INT PRIMARY KEY, nombre TEXT)");
        sql("CREATE INDEX por_total ON v (total)");
        sql("CREATE PROCEDURE llenar() AS BEGIN DECLARE i INT = 0; WHILE i < 2000 DO "
                + "INSERT INTO v VALUES (i, i / 20, i * 7, 'x'); SET i = i + 1; END WHILE; SET i = 0; WHILE i < 100 DO "
                + "INSERT INTO cl VALUES (i, 'c' || i); SET i = i + 1; END WHILE; END");
        sql("CALL llenar()");

        plan("SELECT * FROM v WHERE id = 5", "índice PK_v");
        plan("SELECT * FROM v WHERE s = 'x'", "toda la tabla");
        plan("SELECT * FROM v WHERE total > 100 AND total < 200", "índice por_total");
        plan("SELECT * FROM v ORDER BY total LIMIT 3", "ya en orden");
        plan("SELECT * FROM v ORDER BY total DESC LIMIT 3", "ordenar en memoria");
        comprobar(sql("EXPLAIN SELECT * FROM v JOIN cl ON cl.id = v.cliente WHERE v.id = 7").startsWith("v:"), "orden de tablas");
        comprobar(sql("EXPLAIN SELECT * FROM cl JOIN v ON cl.id = v.cliente WHERE v.id = 7").startsWith("v:"), "orden de tablas");

        filas("SELECT * FROM cl JOIN v ON cl.id = v.cliente WHERE v.id = 47", "2\tc2\t47\t2\t329\tx");
        filas("SELECT id FROM v WHERE total >= 7 AND total <= 21", "1", "2", "3");
        filas("SELECT id FROM v WHERE 21 > total ORDER BY total", "0", "1", "2");
        filas("SELECT id FROM v ORDER BY total LIMIT 2 OFFSET 3", "3", "4");
        filas("SELECT id FROM v ORDER BY total DESC LIMIT 2", "1999", "1998");
        filas("SELECT COUNT(*) FROM v JOIN cl ON cl.id = v.cliente", "2000");
        filas("SELECT cl.nombre, v.id FROM cl LEFT JOIN v ON v.cliente = cl.id + 99 ORDER BY v.id DESC LIMIT 1", "c0\t1999");
        filas("SELECT COUNT(*) FROM cl LEFT JOIN v ON v.cliente = cl.id AND v.total < 0 WHERE v.id IS NULL", "100");
        filas("SELECT COUNT(*) FROM v WHERE total = NULL", "0");

        // La clave cambia mientras se recorre su índice
        sql("UPDATE v SET id = id + 1");
        filas("SELECT MIN(id), MAX(id), COUNT(*) FROM v", "1\t2000\t2000");
        filas("SELECT total FROM v WHERE id = 2000", "13993");
        filas("SELECT total FROM v WHERE id = 0");
    }

    private static void plan(String consulta, String esperado) {
        String plan = sql("EXPLAIN " + consulta);
        comprobar(plan.toUpperCase().contains(esperado.toUpperCase()), consulta + ": " + plan);
    }

    private static String sql(String consulta) {
        return executor.execute(consulta);
    }

    // Con índice debe encontrar lo mismo que sin él
    private static void likeConIndice() {

        String largo = "largo".repeat(190);

        sql("CREATE TABLE li (id SERIAL, a TEXT, b TEXT)");
        for (String texto : new String[]{"abc", "abd", "ab", "abcd", "aBc", "ab%c", "ab_c", "a\\b", "ñandú", "ñ", "😀x", "", " ab", largo + "1", largo + "2"}) {
            for (int i = 0; i < 10; i++) {
                sql("INSERT INTO li (a, b) VALUES ('" + texto + "', '" + texto + "')");
            }
        }
        sql("INSERT INTO li (a, b) VALUES (NULL, NULL)");
        sql("CREATE INDEX li_b ON li (b)");

        for (String patron : new String[]{"ab%", "abc", "ab_", "ab\\%%", "ab\\_c", "a\\\\%", "ñ%", "😀%", "zz%", "%b%", "_b%", "",
                largo + "%", largo + "1", "largo%2"}) {
            filas("SELECT id FROM li WHERE b LIKE '" + patron + "' ORDER BY id",
                    sql("SELECT id FROM li WHERE a LIKE '" + patron + "' ORDER BY id").lines().skip(2).map(String::strip).toArray(String[]::new));
        }

        filas("SELECT COUNT(*) FROM li WHERE b LIKE 'ab!%%' ESCAPE '!'", "10");
        filas("SELECT COUNT(*) FROM li WHERE b LIKE 'ab%' AND b > 'abc' AND b < 'abd'", "10");
        filas("SELECT COUNT(*) FROM li WHERE b NOT LIKE 'ab%'", "90");
        if (!sql("EXPLAIN SELECT id FROM li WHERE b LIKE 'ab' || '%'").contains("índice li_b por b")) {
            throw new AssertionError("LIKE no usa bien el índice");
        }
        if (!sql("EXPLAIN SELECT id FROM li WHERE b LIKE '%b'").contains("toda la tabla")) {
            throw new AssertionError("LIKE no usa bien el índice");
        }
    }

    private static void filas(String consulta, String... esperadas) {
        var actuales = sql(consulta).lines().skip(2).map(String::strip).toList();
        comprobar(actuales.equals(Arrays.asList(esperadas)), consulta + " devolvió " + actuales);
    }

    private static void falla(String consulta) {
        try {
            sql(consulta);
        } catch (IllegalArgumentException e) {
            return;
        }
        throw new AssertionError("Debió fallar: " + consulta.substring(0, Math.min(200, consulta.length())));
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
