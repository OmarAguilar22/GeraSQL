package com.gerasql;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.function.BooleanSupplier;

// Una copia que sigue a otro servidor: al empezar, mientras cambia, tras cortes, y al quedarse como principal. Ejecutar main
public class ReplicaCheck {

    private static final String ADMIN = "secreto-admin";
    private static final String ANA = "secreto-de-ana";

    private static Path carpeta;
    private static String clave;

    public static void main(String[] args) throws Exception {

        carpeta = Files.createTempDirectory("gsql");
        clave = ClaveDeRed.generar();

        try {
            limite();
            copiar();
        } finally {
            try (var archivos = Files.walk(carpeta)) {
                for (Path archivo : archivos.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(archivo);
                }
            }
        }

        System.out.println("OK");
    }

    private static void limite() {
        comprobar(Servidor.conexiones(null) == 50 && Servidor.conexiones(" 200 ") == 200, "límite de conexiones");
        falla("GERASQL_CONEXIONES", () -> Servidor.conexiones("0"));
        falla("GERASQL_CONEXIONES", () -> Servidor.conexiones("muchas"));
    }

    private record Nodo(Servidor servidor, Executor executor, int puerto) {
    }

    private static Path ruta(String nombre, String extension) {
        return carpeta.resolve(nombre + extension);
    }

    private static void crear(String nombre) throws IOException {
        try (Executor executor = SqlCheck.abrir(ruta(nombre, ".db"))) {
            executor.crearLlaveServidor(ruta(nombre, ".llave"));
        }
        Tls.crearCertificado(ruta(nombre, ".p12"));
    }

    // puerto es 0 para uno libre
    private static Nodo arrancar(String nombre, int puerto) throws IOException {

        Executor executor = new Executor(ruta(nombre, ".db"), ruta(nombre, ".testigo"));
        executor.abrirConLlave(Files.readString(ruta(nombre, ".llave")).toCharArray());

        try {
            if (Files.exists(ruta(nombre, ".replica"))) {
                Replica.seguir(executor, ruta(nombre, ".db"), ruta(nombre, ".replica"));
            } else {
                Replica.dejar(ruta(nombre, ".db"));
            }
        } catch (RuntimeException e) {
            executor.close();
            throw e;
        }

        Servidor servidor = new Servidor(executor, ruta(nombre, ".s"), Duration.ofSeconds(20), Duration.ofSeconds(20));

        return new Nodo(servidor, executor, servidor.escucharRed(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), puerto), ruta(nombre, ".p12"), clave));
    }

    private static void configurar(String copia, String principal, int puerto, String usuario, String password) throws IOException {
        Files.writeString(ruta(copia, ".replica"), "PRIMARIO=127.0.0.1:" + puerto + "\nHUELLA=" + Tls.huella(ruta(principal, ".p12"))
                + "\nCLAVE_DE_RED=" + clave + "\nUSUARIO=" + usuario + "\nPASSWORD=" + password + "\n");
    }

    private static void copiar() throws Exception {

        crear("a");
        crear("b");

        Nodo a = arrancar("a", 0);

        try (Conexion admin = a.executor().abrirSesion("admin", ADMIN.toCharArray())) {

            admin.execute("CREATE TABLE t (id INT PRIMARY KEY, s TEXT)");
            llenar(admin, 0, 3000);
            admin.execute("CREATE USER ana PASSWORD '" + ANA + "'");
            admin.execute("GRANT SELECT, INSERT ON t TO ana");
            admin.execute("CREATE FUNCTION doble(n INT) RETURNS INT AS BEGIN RETURN n * 2; END");

            configurar("b", "a", a.puerto(), "admin", ADMIN);
            Nodo b = arrancar("b", 0);

            try {

                // Los usuarios también se copian, con su contraseña y sus permisos
                espera("copia inicial", () -> cuenta(b, "ana", ANA) == 3000);

                try (Conexion ana = b.executor().abrirSesion("ana", ANA.toCharArray());
                     Conexion otro = b.executor().abrirSesion("admin", ADMIN.toCharArray())) {

                    falla("copia", () -> ana.execute("INSERT INTO t VALUES (-1, 'x')"));
                    falla("copia", () -> otro.execute("CREATE TABLE x (id INT)"));
                    falla("copia", () -> otro.execute("SELECT * FROM t WHERE id = 1 FOR UPDATE"));
                    ana.execute("BEGIN");
                    ana.execute("SELECT COUNT(*) FROM t WHERE s <> 'update'");
                    ana.execute("COMMIT");
                    comprobar(otro.execute("SELECT doble(21)").contains("42"), "las funciones también se copian");

                    // Lo que no se confirma no llega
                    admin.execute("BEGIN");
                    admin.execute("DELETE FROM t");
                    Thread.sleep(300);
                    comprobar(cuenta(b, "ana", ANA) == 3000, "sin confirmar");
                    admin.execute("ROLLBACK");

                    llenar(admin, 3000, 200);
                    admin.execute("CREATE TABLE nueva (id INT)");
                    admin.execute("INSERT INTO nueva VALUES (7)");
                    espera("tabla nueva", () -> {
                        try {
                            return otro.execute("SELECT * FROM nueva").contains("7");
                        } catch (IllegalArgumentException e) {
                            return false;
                        }
                    });
                    comprobar(cuenta(b, "ana", ANA) == 3200, "filas nuevas");

                    // Por el índice se llega a lo mismo
                    comprobar(otro.execute("SELECT s FROM t WHERE id = 3100").contains("s3100"), "índice");
                }

            } finally {
                b.servidor().close();
            }

            // Lo que cambió mientras estaba apagada
            admin.execute("UPDATE t SET s = 'cambiada' WHERE id < 10");
            admin.execute("DELETE FROM t WHERE id >= 3100");
            Nodo otra = arrancar("b", 0);

            try {
                espera("tras un corte", () -> cuenta(otra, "ana", ANA) == 3100);
            } finally {
                otra.servidor().close();
            }

            // Solo un administrador puede copiar
            crear("c");
            configurar("c", "a", a.puerto(), "ana", ANA);
            Nodo c = arrancar("c", 0);

            try {
                Thread.sleep(1500);
                comprobar(c.executor().abrirSesion("ana", ANA.toCharArray()) == null, "un usuario normal no puede copiar la base");
            } finally {
                c.servidor().close();
            }
        }

        // Sin su archivo, la copia pasa a ser la principal. Su primera escritura no choca con lo copiado
        a.servidor().close();
        Files.delete(ruta("b", ".replica"));
        Nodo b = arrancar("b", 0);

        try (Conexion admin = b.executor().abrirSesion("admin", ADMIN.toCharArray())) {
            llenar(admin, 5000, 500);
            admin.execute("CREATE TABLE propia (id INT)");
            comprobar(cuenta(b, "admin", ADMIN) == 3600, "ya admite cambios");
        } finally {
            b.servidor().close();
        }

        // Y no vuelve a ser copia sin más: perdería lo suyo
        configurar("b", "a", 1, "admin", ADMIN);
        falla("ya tiene tablas", () -> arrancar("b", 0));
        Files.delete(ruta("b", ".replica"));

        Nodo intacta = arrancar("b", 0);
        comprobar(cuenta(intacta, "admin", ADMIN) == 3600, "sigue todo tras reabrir");
        intacta.servidor().close();
    }

    private static void llenar(Conexion conexion, int desde, int cuantas) {

        StringBuilder sql = new StringBuilder("INSERT INTO t VALUES ");

        for (int i = desde; i < desde + cuantas; i++) {
            sql.append(i == desde ? "" : ", ").append("(").append(i).append(", 's").append(i).append("')");
        }

        conexion.execute(sql.toString());
    }

    // -1 si ese usuario o la tabla aún no están
    private static int cuenta(Nodo nodo, String usuario, String password) {

        try (Conexion conexion = nodo.executor().abrirSesion(usuario, password.toCharArray())) {
            return conexion == null ? -1 : Integer.parseInt(conexion.execute("SELECT COUNT(*) FROM t").lines().skip(2).findFirst().orElseThrow().strip());
        } catch (IllegalArgumentException | SecurityException e) {
            return -1;
        }
    }

    private static void espera(String que, BooleanSupplier condicion) throws InterruptedException {

        for (int i = 0; i < 150; i++) {
            if (condicion.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }

        throw new AssertionError("No llegó: " + que);
    }

    private interface Accion {
        void hacer() throws Exception;
    }

    private static void falla(String error, Accion accion) {
        try {
            accion.hacer();
        } catch (Exception e) {
            comprobar(String.valueOf(e.getMessage()).contains(error), "otro error: " + e);
            return;
        }
        throw new AssertionError("Debió fallar con: " + error);
    }

    private static void comprobar(boolean condicion, String que) {
        if (!condicion) {
            throw new AssertionError(que);
        }
    }
}
