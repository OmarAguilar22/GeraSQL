package com.gerasql;

import com.gerasql.storage.Pager;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

// Ataques al archivo, y varios clientes conectados al servidor. Ejecutar main
public class ServidorCheck {

    // Lo que ocupa cada página cifrada en el archivo
    private static final int BLOQUE = 4096 + 28;

    private static final String ADMIN = "secreto-admin";
    private static final String ANA = "secreto-de-ana";

    private static Path db;
    private static Path llave;
    private static Path testigo;
    private static Path carpeta;

    public static void main(String[] args) throws Exception {

        carpeta = Files.createTempDirectory("gsql");
        db = carpeta.resolve("b.db");
        llave = carpeta.resolve("llave");
        testigo = carpeta.resolve("testigo");

        try {
            archivoDirecto();
            versionesAnteriores();
            administradorEliminado();
            clientes();
        } finally {
            try (var archivos = Files.list(carpeta)) {
                for (Path archivo : archivos.toList()) {
                    Files.delete(archivo);
                }
            }
            Files.delete(carpeta);
        }

        System.out.println("OK");
    }

    // La contraseña de un usuario normal no abre el archivo, aunque lo copie
    private static void archivoDirecto() throws Exception {

        try (Executor executor = SqlCheck.abrir(db)) {
            executor.execute("CREATE TABLE t (id INT PRIMARY KEY, s TEXT)");
            executor.execute("INSERT INTO t VALUES (1, 'uno')");
            executor.execute("CREATE USER ana PASSWORD '" + ANA + "'");
            executor.execute("CREATE USER jefe PASSWORD 'secreto-de-jefe' ADMIN");
            executor.execute("GRANT SELECT, INSERT ON t TO ana");
        }

        comprobar(!abre("ana", ANA), "ana no debe poder abrir el archivo");
        comprobar(abre("jefe", "secreto-de-jefe"), "un administrador sí");
    }

    private static void versionesAnteriores() throws Exception {

        byte[] antes = Files.readAllBytes(db);

        try (Executor executor = SqlCheck.abrir(db)) {
            executor.execute("REVOKE SELECT ON t FROM ana");
            executor.execute("UPDATE t SET s = 'dos'");
        }

        byte[] despues = Files.readAllBytes(db);
        Path archivoHuellas = Path.of(db + "-huellas");
        byte[] huellas = Files.readAllBytes(archivoHuellas);
        int rechazadas = 0;

        // Volver a poner cualquier bloque anterior se detecta: el catálogo, los datos o el encabezado
        for (int b = 0; b < antes.length / BLOQUE; b++) {

            byte[] mezcla = despues.clone();
            System.arraycopy(antes, b * BLOQUE, mezcla, b * BLOQUE, BLOQUE);

            if (!Arrays.equals(mezcla, despues)) {
                Files.write(db, mezcla);
                Files.delete(archivoHuellas);
                falla("bloque anterior " + b, () -> abre("admin", ADMIN));

                // Con las huellas guardadas no se lee todo al abrir: falla al leer esa página, y solo esa
                Files.write(archivoHuellas, huellas);
                comprobar(b == 0 ? ilegibles() == null : List.of(b - 1).equals(ilegibles()), "con huellas, bloque anterior " + b + ": " + ilegibles());
                rechazadas++;
            }
        }

        comprobar(rechazadas >= 3, "solo se probaron " + rechazadas);

        // Unas huellas que no son las del sello no sirven de nada: se comprueba todo
        Files.write(db, despues);
        huellas[5] ^= 1;
        Files.write(archivoHuellas, huellas);
        comprobar(List.of().equals(ilegibles()), "con huellas falsas se lee la base entera");

        Files.write(db, Arrays.copyOf(despues, despues.length - BLOQUE));
        falla("archivo recortado", () -> abre("admin", ADMIN));
        Files.write(db, despues);

        // Restaurar el archivo entero solo lo delata el testigo
        try (Executor executor = SqlCheck.abrir(db)) {
            executor.crearLlaveServidor(llave);
        }

        abrirServidor().close();
        antes = Files.readAllBytes(db);

        try (Executor executor = abrirServidor(); Conexion admin = executor.abrirSesion("admin", ADMIN.toCharArray())) {
            admin.execute("UPDATE t SET s = 'tres'");
        }

        despues = Files.readAllBytes(db);
        Files.write(db, antes);
        falla("archivo restaurado", () -> abrirServidor().close());
        Files.write(db, despues);
        abrirServidor().close();
    }

    // Páginas que no se pueden leer; null si ni siquiera se abre
    private static List<Integer> ilegibles() throws Exception {

        List<Integer> malas = new ArrayList<>();

        try (Pager pager = new Pager(db, null)) {

            try {
                if (!pager.desbloquear("ADMIN", ADMIN.toCharArray())) {
                    return null;
                }
            } catch (IllegalStateException e) {
                return null;
            }

            for (int p = 0; p < Files.size(db) / BLOQUE - 1; p++) {
                try {
                    pager.pagina(p);
                } catch (IllegalStateException e) {
                    malas.add(p);
                }
            }
        }

        return malas;
    }

    // Quien tuvo la clave maestra no puede leer lo que se escribe después de eliminarlo
    private static void administradorEliminado() throws Exception {

        try (Executor executor = abrirServidor()) {
            comprobar(executor.abrirSesion("jefe", "secreto-de-jefe".toCharArray()) != null, "jefe debe poder entrar");
        }

        comprobar(abre("jefe", "secreto-de-jefe"), "al entrar por el servidor recupera su ranura");

        byte[] antes = Files.readAllBytes(db);

        // Los administradores solo se cambian desde el servidor: perdería su llave
        try (Executor executor = SqlCheck.abrir(db)) {
            falla("cambio local", () -> executor.execute("DROP USER jefe"));
            falla("cambio local", () -> executor.execute("ALTER USER admin PASSWORD 'otra-contraseña' REPLACE '" + ADMIN + "'"));
        }

        try (Executor executor = abrirServidor()) {

            Conexion admin = executor.abrirSesion("admin", ADMIN.toCharArray());
            Conexion jefe = executor.abrirSesion("jefe", "secreto-de-jefe".toCharArray());

            admin.execute("DROP USER jefe");
            falla("sesión de un eliminado", () -> jefe.execute("SELECT * FROM t"));
            comprobar(executor.abrirSesion("jefe", "secreto-de-jefe".toCharArray()) == null, "jefe ya no existe");
            comprobar(executor.abrirSesion("admin", ADMIN.toCharArray()) != null, "admin sigue");
        }

        comprobar(!abre("jefe", "secreto-de-jefe"), "jefe no debe abrir el archivo");
        comprobar(abre("admin", ADMIN), "admin debe abrir el archivo");

        // Con su encabezado antiguo tampoco
        byte[] despues = Files.readAllBytes(db);
        byte[] mezcla = despues.clone();
        System.arraycopy(antes, 0, mezcla, 0, BLOQUE);
        Files.write(db, mezcla);
        falla("encabezado antiguo", () -> abre("jefe", "secreto-de-jefe"));
        Files.write(db, despues);
    }

    private static void clientes() throws Exception {

        Path socket = carpeta.resolve("s");
        Path certificado = carpeta.resolve("p12");

        Tls.crearCertificado(certificado);
        String huella = Tls.huella(certificado);
        String clave = ClaveDeRed.generar();

        Servidor servidor = new Servidor(abrirServidor(), socket, Duration.ofSeconds(3), Duration.ofSeconds(1));
        int puerto = servidor.escucharRed(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), certificado, clave);
        InetSocketAddress red = new InetSocketAddress(InetAddress.getLoopbackAddress(), puerto);

        Thread hilo = new Thread(() -> {
            try {
                servidor.atender();
            } catch (IOException e) {
                e.printStackTrace();
            }
        });
        hilo.start();

        try {

            // Sin la huella correcta no se llega a enviar la contraseña
            falla("huella desconocida", () -> new Cliente(red, null, clave).close());
            falla("huella distinta", () -> new Cliente(red, "00".repeat(32), clave).close());

            // Ni con la contraseña correcta se entra sin la clave de red
            try (Cliente sinClave = new Cliente(red, huella, ClaveDeRed.generar())) {
                falla("clave de red incorrecta", () -> sinClave.iniciarSesion("admin", ADMIN));
            }

            falla("clave de red mal copiada", () -> new Cliente(red, huella, clave.substring(1)).close());

            // Un conector de otra versión recibe el motivo, aunque ya haya enviado usuario y contraseña
            try (Socket otro = Tls.conectar(red, huella)) {
                Canal canal = ClaveDeRed.canal(otro, otro.getInputStream(), otro.getOutputStream(), clave, false);
                canal.enviar("GeraSQL/99 json");
                canal.enviar("admin");
                canal.enviar(ADMIN);
                Canal.Respuesta respuesta = canal.recibirRespuesta(parte -> { });
                comprobar(!respuesta.correcta() && respuesta.texto().contains("GeraSQL/1"), "versión no compatible");
            }

            // Lo que no es TLS no afecta a los demás
            try (Socket basura = new Socket(red.getAddress(), puerto)) {
                basura.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".getBytes());
            }

            try (Cliente admin = new Cliente(socket); Cliente ana = new Cliente(red, huella, clave)) {

                comprobar(admin.iniciarSesion("admin", ADMIN), "admin por socket");
                comprobar(!ana.iniciarSesion("ana", "contraseña-mala"), "contraseña mala");
                comprobar(!ana.iniciarSesion("#SERVIDOR", Files.readString(llave)), "la llave no es un usuario");
                comprobar(ana.iniciarSesion("ana", ANA), "ana por red");

                falla("sin permiso", () -> ana.execute("SELECT * FROM t"));
                ana.execute("INSERT INTO t VALUES (2, 'ñandú €')");
                comprobar(admin.execute("SELECT s FROM t WHERE id = 2").contains("ñandú €"), "se ven los cambios");

                // Un WHILE infinito se corta y no detiene a los demás
                admin.execute("CREATE PROCEDURE infinito() AS BEGIN WHILE 1 = 1 DO DELETE FROM t WHERE id = 99; END WHILE; END");
                falla("tiempo máximo", () -> admin.execute("CALL infinito()"));

                // Leer no espera a quien escribe, y no ve lo que no confirmó
                admin.execute("GRANT SELECT ON t TO ana");
                admin.execute("BEGIN");
                admin.execute("DELETE FROM t");
                comprobar(admin.isEnTransaccion(), "debe saber que hay una transacción");
                comprobar(admin.execute("SELECT COUNT(*) FROM t").endsWith("0\t"), "admin ve sus cambios");
                long antes = System.nanoTime();
                comprobar(ana.execute("SELECT COUNT(*) FROM t").endsWith("2\t"), "ana no debe ver lo no confirmado");
                comprobar(System.nanoTime() - antes < 700_000_000, "ana no debe esperar");

                // Cambiar lo que otro cambió sí espera
                String[] escrito = new String[1];
                Thread espera = new Thread(() -> escrito[0] = ana.execute("INSERT INTO t VALUES (2, 'x')"));
                espera.start();
                espera.join(700);
                comprobar(escrito[0] == null, "ana debía esperar para escribir");
                admin.execute("COMMIT");
                espera.join();
                admin.execute("INSERT INTO t VALUES (1, 'x')");

                // Un resultado grande llega en varias partes
                int[] partes = new int[1];
                admin.execute("CREATE TABLE larga (s TEXT)");
                for (int i = 0; i < 40; i++) {
                    admin.execute("INSERT INTO larga VALUES ('" + "x".repeat(3000) + "')");
                }
                ana.execute("SELECT 1");
                admin.execute("SELECT * FROM larga", parte -> partes[0]++);
                comprobar(partes[0] > 2, "llegó en " + partes[0] + " partes");

                // Una transacción abandonada se deshace sola
                ana.execute("BEGIN");
                ana.execute("INSERT INTO t VALUES (3, 'x')");
                admin.execute("INSERT INTO t VALUES (3, 'de admin')");
                admin.execute("DELETE FROM t WHERE id = 3");
                comprobar(admin.execute("SELECT COUNT(*) FROM t").endsWith("2\t"), "transacción abandonada");
                falla("conexión cortada", () -> ana.execute("COMMIT"));
            }

            // Ni callar ni dejar de leer retiene al servidor: el tiempo de espera corta a los dos
            try (Socket mudo = new Socket(red.getAddress(), puerto); Cliente admin = new Cliente(socket)) {

                admin.iniciarSesion("admin", ADMIN);
                admin.execute("CREATE TABLE grande (s TEXT)");
                admin.execute("CREATE PROCEDURE llenar() AS BEGIN DECLARE i INT = 0; WHILE i < 3000 DO "
                        + "INSERT INTO grande VALUES ('" + "x".repeat(3000) + "'); SET i = i + 1; END WHILE; END");
                admin.execute("CALL llenar()");

                var sordo = Tls.conectar(red, huella);
                Canal canal = ClaveDeRed.canal(sordo, sordo.getInputStream(), sordo.getOutputStream(), clave, false);
                canal.enviar(Canal.SALUDO_TEXTO);
                canal.enviar("admin");
                canal.enviar(ADMIN);
                comprobar(canal.recibirRespuesta(parte -> { }).correcta(), "sordo debe entrar");
                canal.enviar("BEGIN");
                canal.recibirRespuesta(parte -> { });
                canal.enviar("SELECT * FROM grande");

                mudo.setSoTimeout(8000);
                comprobar(mudo.getInputStream().read() == -1, "debía cortar al que calla");
                admin.execute("INSERT INTO grande VALUES ('el turno debe quedar libre')");
                comprobar(admin.execute("SELECT COUNT(*) FROM grande").endsWith("3001\t"), "faltan filas en grande");
                sordo.close();
            }

            // Varios clientes escribiendo a la vez no pierden nada
            List<Thread> hilos = new ArrayList<>();
            int[] correctos = new int[6];

            for (int c = 0; c < correctos.length; c++) {
                int cliente = c;
                Thread escritor = new Thread(() -> {
                    try (Cliente conexion = new Cliente(red, huella, clave)) {
                        conexion.iniciarSesion("ana", ANA);
                        for (int i = 0; i < 30; i++) {
                            conexion.execute("INSERT INTO t VALUES (" + (1000 * (cliente + 1) + i) + ", 'x')");
                            correctos[cliente]++;
                        }
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                });
                escritor.start();
                hilos.add(escritor);
            }

            for (Thread escritor : hilos) {
                escritor.join();
            }

            comprobar(Arrays.stream(correctos).allMatch(n -> n == 30), "fallaron inserciones " + Arrays.toString(correctos));

            try (Cliente admin = new Cliente(red, huella, clave); Cliente ana = new Cliente(red, huella, clave)) {

                admin.iniciarSesion("admin", ADMIN);
                ana.iniciarSesion("ana", ANA);
                comprobar(admin.execute("SELECT COUNT(*) FROM t WHERE id >= 1000").endsWith("180\t"), "faltan filas");

                // Cambiar una contraseña cierra las sesiones de ese usuario, salvo la que la cambia
                admin.execute("ALTER USER ana PASSWORD 'secreto-nuevo-ana'");
                falla("sesión con la contraseña anterior", () -> ana.execute("SELECT 1"));
                admin.execute("ALTER USER admin PASSWORD 'secreto-nuevo-admin' REPLACE '" + ADMIN + "'");
                admin.execute("SELECT 1");
            }

            // Tras cinco fallos, ni la contraseña correcta sirve durante un minuto
            for (int i = 0; i < 2; i++) {
                try (Cliente cliente = new Cliente(red, huella, clave)) {
                    for (int j = 0; j < 3; j++) {
                        comprobar(!cliente.iniciarSesion("ana", i + j < 3 ? "mala-mala-mala" : "secreto-nuevo-ana"), "debía fallar");
                    }
                }
            }

            try (Cliente cliente = new Cliente(red, huella, clave)) {
                comprobar(!cliente.iniciarSesion("ana", "secreto-nuevo-ana"), "ana debía estar bloqueada");
                comprobar(cliente.iniciarSesion("admin", "secreto-nuevo-admin"), "los demás no");
            }

        } finally {
            servidor.close();
            hilo.join();
        }

        comprobar(!abre("admin", ADMIN), "la contraseña anterior no abre el archivo");
        comprobar(abre("admin", "secreto-nuevo-admin"), "la nueva sí");
        abrirServidor().close();
    }

    private static Executor abrirServidor() throws IOException {

        Executor executor = new Executor(db, testigo);

        try {
            executor.abrirConLlave(Files.readString(llave).toCharArray());
            return executor;
        } catch (RuntimeException e) {
            executor.close();
            throw e;
        }
    }

    private static boolean abre(String usuario, String password) {
        try (Executor executor = new Executor(db)) {
            return executor.iniciarSesion(usuario, password.toCharArray());
        }
    }

    private interface Accion {
        void hacer() throws Exception;
    }

    private static void falla(String caso, Accion accion) {
        try {
            accion.hacer();
        } catch (Exception e) {
            return;
        }
        throw new AssertionError("Debió fallar: " + caso);
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
