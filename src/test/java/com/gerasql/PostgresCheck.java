package com.gerasql;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;

// El protocolo de PostgreSQL, con un cliente mínimo que muestra lo que recibe. Ejecutar main
// Con un número, deja el servidor abierto en ese puerto para probarlo con otros programas
public class PostgresCheck {

    private static final String ADMIN = "secreto-admin";

    private static InetSocketAddress direccion;

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gsql");
        Path certificado = carpeta.resolve("p12");

        Executor executor = SqlCheck.abrir(carpeta.resolve("b.db"));
        Tls.crearCertificado(certificado);

        try (Servidor servidor = new Servidor(executor, carpeta.resolve("s"), Duration.ofSeconds(5), Duration.ofSeconds(5))) {

            int puerto = servidor.escucharPostgres(new InetSocketAddress(
                    InetAddress.getLoopbackAddress(), args.length > 0 ? Integer.parseInt(args[0]) : 0), certificado);
            direccion = new InetSocketAddress(InetAddress.getLoopbackAddress(), puerto);

            if (args.length > 0) {
                System.out.println("En " + direccion);
                Thread.sleep(Long.MAX_VALUE);
            }

            entrar();
            simples();
            transacciones();
            preparadas();
            binario();
            dañados();
        } finally {
            try (var archivos = Files.walk(carpeta)) {
                for (Path archivo : archivos.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(archivo);
                }
            }
        }

        System.out.println("OK");
    }

    private static class Cliente implements Closeable {

        private final Socket socket;
        private final DataInputStream entrada;
        private final DataOutputStream salida;
        private final ByteArrayOutputStream pendiente = new ByteArrayOutputStream();

        Cliente(String usuario, String password) throws Exception {

            Socket plano = new Socket(direccion.getAddress(), direccion.getPort());
            plano.getOutputStream().write(ByteBuffer.allocate(8).putInt(8).putInt(80877103).array());

            if (plano.getInputStream().read() != 'S') {
                throw new AssertionError("Debe admitir TLS");
            }

            SSLContext contexto = SSLContext.getInstance("TLS");
            contexto.init(null, new TrustManager[]{new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] cadena, String tipo) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] cadena, String tipo) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }}, null);

            socket = contexto.getSocketFactory().createSocket(plano, "localhost", plano.getPort(), true);
            socket.setSoTimeout(10_000);
            entrada = new DataInputStream(socket.getInputStream());
            salida = new DataOutputStream(socket.getOutputStream());

            byte[] datos = ("user\0" + usuario + "\0database\0x\0\0").getBytes(StandardCharsets.UTF_8);
            salida.writeInt(datos.length + 8);
            salida.writeInt(196608);
            salida.write(datos);
            mensaje('p', password + "\0");
        }

        // partes: textos en UTF-8, Integer de 4 bytes, Short de 2 y byte[]
        Cliente mensaje(char tipo, Object... partes) throws IOException {

            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream datos = new DataOutputStream(bytes);

            for (Object parte : partes) {
                switch (parte) {
                    case String s -> datos.write(s.getBytes(StandardCharsets.UTF_8));
                    case Integer n -> datos.writeInt(n);
                    case Short n -> datos.writeShort(n);
                    default -> datos.write((byte[]) parte);
                }
            }

            DataOutputStream todo = new DataOutputStream(pendiente);
            todo.writeByte(tipo);
            todo.writeInt(bytes.size() + 4);
            bytes.writeTo(todo);

            return this;
        }

        // Hasta que el servidor espera otra instrucción, o cierra. Ejemplo: T(id:23) D(1) C(SELECT 1) Z(I)
        String recibir() throws IOException {

            salida.write(pendiente.toByteArray());
            pendiente.reset();

            StringBuilder texto = new StringBuilder();
            int tipo;

            while ((tipo = entrada.read()) >= 0) {

                byte[] bytes = new byte[entrada.readInt() - 4];
                entrada.readFully(bytes);
                ByteBuffer datos = ByteBuffer.wrap(bytes);

                if (tipo == 'S' || tipo == 'K') {
                    continue;
                }

                texto.append(texto.isEmpty() ? "" : " ").append((char) tipo).append(switch (tipo) {
                    case 'T' -> {
                        StringBuilder columnas = new StringBuilder("(");
                        for (int n = datos.getShort(); n > 0; n--) {
                            columnas.append(texto(datos)).append(':').append(datos.position(datos.position() + 6).getInt()).append(n > 1 ? "," : ")");
                            datos.position(datos.position() + 8);
                        }
                        yield columnas;
                    }
                    case 'D' -> {
                        StringBuilder valores = new StringBuilder("(");
                        for (int n = datos.getShort(); n > 0; n--) {
                            int longitud = datos.getInt();
                            byte[] valor = new byte[Math.max(longitud, 0)];
                            datos.get(valor);
                            String leido = new String(valor, StandardCharsets.UTF_8);
                            valores.append(longitud < 0 ? "null" : leido.chars().allMatch(c -> c >= ' ' && c != 0xfffd) ? leido
                                    : "x" + HexFormat.of().formatHex(valor)).append(n > 1 ? "," : ")");
                        }
                        yield valores;
                    }
                    case 'C' -> "(" + texto(datos) + ")";
                    case 'E' -> {
                        String codigo = "";
                        for (byte campo = datos.get(); campo != 0; campo = datos.get()) {
                            String valor = texto(datos);
                            codigo = campo == 'C' ? valor : codigo;
                        }
                        yield "(" + codigo + ")";
                    }
                    case 'Z' -> "(" + (char) datos.get() + ")";
                    case 'R' -> "(" + datos.getInt() + ")";
                    default -> "";
                });

                if (tipo == 'Z') {
                    break;
                }
            }

            return texto.toString();
        }

        String consultar(String sql) throws IOException {
            return mensaje('Q', sql + "\0").recibir();
        }

        // Como los programas normales: los valores como texto y sin decir su tipo
        String preparar(String sql, String... valores) throws IOException {

            mensaje('P', "\0" + sql + "\0", (short) 0);

            Object[] partes = new Object[2 * valores.length + 4];
            partes[0] = "\0\0";
            partes[1] = (short) 0;
            partes[2] = (short) valores.length;

            for (int i = 0; i < valores.length; i++) {
                byte[] valor = valores[i] == null ? new byte[0] : valores[i].getBytes(StandardCharsets.UTF_8);
                partes[3 + 2 * i] = valores[i] == null ? -1 : valor.length;
                partes[4 + 2 * i] = valor;
            }

            partes[partes.length - 1] = (short) 0;

            return mensaje('B', partes).mensaje('D', "P\0").mensaje('E', "\0", 0).mensaje('S').recibir();
        }

        private static String texto(ByteBuffer datos) {
            int inicio = datos.position();
            while (datos.get() != 0) {
                // Hasta el final
            }
            return new String(datos.array(), inicio, datos.position() - inicio - 1, StandardCharsets.UTF_8);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static Cliente admin() throws Exception {
        Cliente cliente = new Cliente("admin", ADMIN);
        igual("R(3) R(0) Z(I)", cliente.recibir());
        return cliente;
    }

    private static void entrar() throws Exception {

        try (Cliente malo = new Cliente("admin", "otra")) {
            igual("R(3) E(28P01)", malo.recibir());
        }

        // Sin TLS no se llega a pedir la contraseña
        try (Socket plano = new Socket(direccion.getAddress(), direccion.getPort())) {
            plano.getOutputStream().write(ByteBuffer.allocate(9).putInt(9).putInt(196608).put((byte) 0).array());
            comprobar(new String(plano.getInputStream().readAllBytes(), StandardCharsets.UTF_8).contains("28000"), "sin TLS");
        }

        admin().close();
    }

    private static void simples() throws Exception {
        try (Cliente c = admin()) {

            // Lo que un ORM envía al conectarse y al crear sus tablas
            igual("C(SET) C(SET) C(SET) Z(I)", c.consultar("SET standard_conforming_strings=on;SET client_min_messages TO warning;"
                    + "SET TIME ZONE INTERVAL '+00:00' HOUR TO MINUTE"));
            igual("T(server_version:25) D(15.0) C(SHOW) Z(I)", c.consultar("SHOW SERVER_VERSION;"));
            igual("T(typname:25,oid:23) C(SELECT 0) Z(I)", c.consultar(
                    "SELECT typname, oid FROM pg_type WHERE (typtype = 'b' AND typname IN ('hstore', 'geometry'))"));
            igual("C(CREATE TABLE) Z(I)", c.consultar("CREATE TABLE IF NOT EXISTS \"Notas\" (\"id\" SERIAL, \"titulo\" VARCHAR(255) NOT NULL UNIQUE, "
                    + "\"precio\" NUMERIC(10,2), \"lista\" BOOLEAN DEFAULT false, \"createdAt\" TIMESTAMP WITH TIME ZONE NOT NULL, PRIMARY KEY (\"id\"));"));
            igual("T(table_name:25) D(notas) C(SELECT 1) Z(I)", c.consultar("SELECT table_name FROM information_schema.tables "
                    + "WHERE table_schema = 'public' AND table_name = 'notas'"));
            igual("T(column_name:25,data_type:25,is_nullable:25) D(id,integer,NO) D(titulo,text,NO) C(SELECT 2) Z(I)", c.consultar(
                    "SELECT column_name, data_type, is_nullable FROM information_schema.columns c WHERE c.ordinal_position < 3 ORDER BY ordinal_position"));

            // Varias instrucciones, comentarios, y nada
            igual("C(INSERT 0 1) T(n:23) D(1) C(SELECT 1) Z(I)", c.consultar(
                    "INSERT INTO \"Notas\" VALUES (DEFAULT, 'a;b', 1.50, DEFAULT, '2026-01-01 00:00:00.000 +00:00'); -- otra; cosa\nSELECT 1 AS n;"));
            igual("I Z(I)", c.consultar(" ; "));
            igual("T(t:25,u:25) D(--a,b'--c) C(SELECT 1) Z(I)", c.consultar("SELECT '--a' AS t, /* -- */ E'b\\'--c' AS u -- ' fin"));
            igual("C(UPDATE 1) Z(I)", c.consultar("UPDATE \"Notas\" SET \"lista\" = true"));
            igual("T(precio:1700,lista:16,createdAt:1184) D(1.50,t,2026-01-01 00:00:00+00:00) C(SELECT 1) Z(I)",
                    c.consultar("SELECT \"precio\", \"lista\", \"createdAt\" FROM \"Notas\" AS \"Nota\""));

            // Los códigos que miran los programas
            igual("E(23505) Z(I)", c.consultar("INSERT INTO \"Notas\" (titulo, \"createdAt\") VALUES ('a;b', NOW())"));
            igual("E(23502) Z(I)", c.consultar("INSERT INTO \"Notas\" (titulo, \"createdAt\") VALUES (NULL, NOW())"));
            igual("E(42P01) Z(I)", c.consultar("SELECT * FROM nada"));
            igual("E(42703) Z(I)", c.consultar("SELECT nada FROM \"Notas\""));
            igual("E(42601) Z(I)", c.consultar("SELECT FROM WHERE"));

            // Lo que cambiaría el significado de lo que envía el programa no se acepta en silencio
            igual("E(0A000) Z(I)", c.consultar("SET standard_conforming_strings = off"));
            igual("E(0A000) Z(I)", c.consultar("SET ROLE otro"));
            igual("E(0A000) Z(I)", c.consultar("BEGIN ISOLATION LEVEL SERIALIZABLE"));

            // El cuerpo de una función lleva ';'
            igual("C(CREATE FUNCTION) Z(I)", c.consultar("CREATE FUNCTION doble(n INT) RETURNS INT AS BEGIN RETURN n * 2; END;"));
            igual("T(doble:23) D(8) C(SELECT 1) Z(I)", c.consultar("SELECT doble(4) AS doble"));
        }
    }

    private static void transacciones() throws Exception {
        try (Cliente c = admin()) {
            igual("C(BEGIN) Z(T)", c.consultar("START TRANSACTION;"));
            igual("C(DELETE 1) Z(T)", c.consultar("DELETE FROM \"Notas\""));
            igual("E(42P01) Z(E)", c.consultar("SELECT * FROM nada"));
            igual("E(25P02) Z(E)", c.consultar("SELECT 1"));

            // Tras un error, COMMIT también revierte
            igual("C(ROLLBACK) Z(I)", c.consultar("COMMIT"));
            igual("T(n:23) D(1) C(SELECT 1) Z(I)", c.consultar("SELECT COUNT(*) AS n FROM \"Notas\""));
            igual("C(ROLLBACK) Z(I)", c.consultar("ROLLBACK"));
        }
    }

    private static void preparadas() throws Exception {
        try (Cliente c = admin()) {

            igual("1 2 T(id:23,titulo:25) D(2,c') C(INSERT 0 1) Z(I)", sinSerie(c.preparar(
                    "INSERT INTO \"Notas\" (\"id\",\"titulo\",\"precio\",\"createdAt\") VALUES (DEFAULT,$1,$2,$3) RETURNING \"id\", \"titulo\"",
                    "c'", "7.25", "2026-02-01T10:00:00.000Z")));
            igual("1 2 T(precio:1700) D(7.25) C(SELECT 1) Z(I)", c.preparar("SELECT precio FROM \"Notas\" WHERE titulo = $1 LIMIT $2", "c'", "1"));
            igual("1 2 n C(UPDATE 0) Z(I)", c.preparar("UPDATE \"Notas\" SET precio = $1 WHERE id = $2", null, "99"));
            igual("1 2 n C(BEGIN) Z(T)", c.preparar("BEGIN"));
            igual("1 2 n C(COMMIT) Z(I)", c.preparar("COMMIT"));
            igual("1 2 E(22P02) Z(I)", c.preparar("SELECT * FROM \"Notas\" WHERE id = $1", "1 OR 1=1"));
            igual("1 E(08P01) Z(I)", c.preparar("SELECT $1"));
            igual("E(42601) Z(I)", c.preparar("SELECT 1; SELECT 2"));

            // Con nombre, descrita antes de ejecutarla y usada dos veces
            c.mensaje('P', "q\0SELECT id, titulo FROM \"Notas\" WHERE id < $1 ORDER BY id\0", (short) 1, 23).mensaje('D', "Sq\0").mensaje('S');
            igual("1 t T(id:23,titulo:25) Z(I)", c.recibir());

            for (int i = 0; i < 2; i++) {
                c.mensaje('B', "\0q\0", (short) 1, (short) 1, (short) 1, 4, 2, (short) 0).mensaje('E', "\0", 0).mensaje('S');
                igual("2 D(1,a;b) C(SELECT 1) Z(I)", c.recibir());
            }
        }
    }

    // Con valores en binario, como hacen algunos programas a partir de cierto número de usos
    private static void binario() throws Exception {
        try (Cliente c = admin()) {

            String sql = "SELECT 1, 2::BIGINT, 1.5::FLOAT, TRUE, 'a', -12345.678, 0.05, 0.00, DATE '2000-01-02', "
                    + "TIMESTAMPTZ '2000-01-01 00:00:01+00:00', '00000000-0000-0001-0000-000000000002'::UUID, '[1]'::JSON, $1::DECIMAL, NULL::INT";
            byte[] numero = ByteBuffer.allocate(14).putShort((short) 3).putShort((short) 1).putShort((short) 0x4000).putShort((short) 3)
                    .putShort((short) 1).putShort((short) 2345).putShort((short) 6780).array();

            c.mensaje('P', "\0" + sql + "\0", (short) 1, 1700)
                    .mensaje('B', "\0\0", (short) 1, (short) 1, (short) 1, 14, numero, (short) 1, (short) 1).mensaje('E', "\0", 0).mensaje('S');

            igual("1 2 D(x00000001,x0000000000000002,x3ff8000000000000,x01,a,x0003000140000003000109291a7c,x0001ffff0000000201f4,"
                    + "x0000000000000002,x00000001,x00000000000f4240,x00000000000000010000000000000002,x015b315d,x0003000140000003000109291a7c,null)"
                    + " C(SELECT 1) Z(I)", c.recibir());
        }
    }

    private static void dañados() throws Exception {

        try (Cliente c = admin()) {
            igual("E(XX000) Z(I)", c.mensaje('B', "\0").mensaje('S').recibir());
            igual("E(34000) Z(I)", c.mensaje('E', "x\0", 0).mensaje('S').recibir());
            igual("E(08P01) Z(I)", c.mensaje('F').mensaje('S').recibir());
        }

        // Cortes a medias y basura no afectan a los demás
        for (byte[] basura : new byte[][]{{}, {0, 0}, {0x7f, 0, 0, 0, 1}, {0, 0, 0, 8, 4, (byte) 0xd2, 0x16, 0x2f, 9, 9, 9}}) {
            try (Socket plano = new Socket(direccion.getAddress(), direccion.getPort())) {
                plano.getOutputStream().write(basura);
            }
        }

        admin().close();
    }

    private static String sinSerie(String texto) {
        return texto.replaceFirst("D\\(\\d+,", "D(2,");
    }

    private static void igual(String esperado, String actual) {
        if (!actual.equals(esperado)) {
            throw new AssertionError("Esperado:\n" + esperado + "\nRecibido:\n" + actual);
        }
    }

    private static void comprobar(boolean condicion, String que) {
        if (!condicion) {
            throw new AssertionError(que);
        }
    }
}
