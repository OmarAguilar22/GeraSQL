package com.gerasql;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

// Las opciones de la consola, ejecutada como otro programa contra un servidor de verdad. Ejecutar main
public class ConsolaCheck {

    private static final String ADMIN = "secreto-admin";

    private static Path carpeta;

    private record Salida(int codigo, String texto, String error) {
    }

    public static void main(String[] args) throws Exception {

        carpeta = Files.createTempDirectory("gsql");
        Path certificado = carpeta.resolve("p12");
        String socket = carpeta.resolve("s").toString();
        String clave = ClaveDeRed.generar();

        Tls.crearCertificado(certificado);

        try (Servidor servidor = new Servidor(
                SqlCheck.abrir(carpeta.resolve("b.db")), Path.of(socket), Duration.ofSeconds(10), Duration.ofSeconds(5))) {

            Thread atencion = new Thread(() -> {
                try {
                    servidor.atender();
                } catch (IOException e) {
                    e.printStackTrace();
                }
            });
            atencion.setDaemon(true);
            atencion.start();

            String puerto = String.valueOf(servidor.escucharRed(
                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), certificado, clave));

            // Con -c, en la salida solo está el resultado
            esperar(0, "", ejecutar(ADMIN, "", "--conectar", socket, "-U", "admin", "-c", "CREATE TABLE t (id INT)"));
            Salida fila = ejecutar(ADMIN, "", "--conectar", socket, "-U", "admin", "-c", "SELECT 7 AS n");
            comprobar(fila.codigo() == 0 && fila.texto().strip().matches("(?i)n\\s+-+\\s+7"), fila);

            Salida mal = ejecutar(ADMIN, "", "--conectar", socket, "-U", "admin", "-c", "SELECT * FROM no_existe");
            comprobar(mal.codigo() == 1 && mal.error().contains("Error: "), mal);

            // La contraseña de la variable se prueba una vez: repetirla bloquearía al usuario
            esperar(1, "incorrectos", ejecutar("otra-distinta", "", "--conectar", socket, "-U", "admin", "-c", "SELECT 1"));
            esperar(1, "GERASQL_CLIENTE_PASSWORD", ejecutar(null, "", "--conectar", socket, "-U", "admin", "-c", "SELECT 1"));
            esperar(1, "GERASQL_CLIENTE_PASSWORD", ejecutar(ADMIN, "", "--conectar", socket, "-c", "SELECT 1"));

            // Por red, la primera vez hay que aceptar la huella
            String[] consulta = {"-p", puerto, "-U", "admin", "-c", "SELECT 7 AS n"};
            esperar(1, "sin -c", ejecutar(ADMIN, "", consulta));

            Salida consola = ejecutar(null, "si\n" + clave + "\n" + ADMIN + "\nSELECT 5 + 6;\n.exit\n",
                    "-h", "127.0.0.1", "-p", puerto, "-U", "admin");
            comprobar(consola.codigo() == 0 && consola.texto().contains("11")
                    && !consola.texto().contains("Usuario: "), consola);

            Salida red = ejecutar(ADMIN, "", consulta);
            comprobar(red.codigo() == 0 && red.texto().equals(fila.texto()), red);

            // Un archivo por la entrada: admite comentarios, sigue tras un error y lo dice al salir
            String[] entrada = {"--conectar", socket, "-U", "admin"};
            Salida archivo = ejecutar(ADMIN, "-- Comentario\nSELECT 3 + 4;\n", entrada);
            comprobar(archivo.codigo() == 0 && archivo.texto().contains("GeraSQL > ") && archivo.texto().contains("7"), archivo);
            archivo = ejecutar(ADMIN, "SELECT * FROM no_existe;\nSELECT 3 + 4;\n", entrada);
            comprobar(archivo.codigo() == 1 && archivo.texto().contains("7") && archivo.error().contains("fallaron: 1"), archivo);
            archivo = ejecutar(ADMIN, "CREATE PROCEDURE x() AS\nBEGIN\n", entrada);
            comprobar(archivo.codigo() == 1 && archivo.texto().contains("falta la línea con /"), archivo);

            Path copia = carpeta.resolve("copia.sql");
            esperar(0, "", ejecutar(ADMIN, "", "-p", puerto, "-U", "admin", "-c", "EXPORT DATABASE TO '" + copia + "'"));
            comprobar(Files.readString(copia).contains("CREATE TABLE"), copia);

            esperar(1, "no válidos", ejecutar(null, "", "-h", "127.0.0.1", "-p", "abc"));
            esperar(1, "una sola vez", ejecutar(null, "", "--conectar", socket, "-p", puerto));
            esperar(1, "Opción no válida: -x", ejecutar(null, "", "-U", "admin", "-x"));
            esperar(1, "Uso: ", ejecutar(null, "", "-U"));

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

    private static Salida ejecutar(String password, String entrada, String... opciones) throws Exception {

        List<String> comando = new ArrayList<>(List.of(
                ProcessHandle.current().info().command().orElseThrow(), "-Duser.home=" + carpeta,
                "-cp", System.getProperty("java.class.path"), "com.gerasql.Main"));
        comando.addAll(List.of(opciones));

        Path texto = carpeta.resolve("salida");
        Path error = carpeta.resolve("error");
        ProcessBuilder programa = new ProcessBuilder(comando).redirectOutput(texto.toFile()).redirectError(error.toFile());
        programa.environment().remove("GERASQL_CLIENTE_PASSWORD");

        if (password != null) {
            programa.environment().put("GERASQL_CLIENTE_PASSWORD", password);
        }

        Process proceso = programa.start();

        try (var destino = proceso.getOutputStream()) {
            destino.write(entrada.getBytes());
        } catch (IOException e) {
            // Terminó sin leer la entrada
        }

        if (!proceso.waitFor(20, TimeUnit.SECONDS)) {
            proceso.destroyForcibly().waitFor();
            throw new AssertionError("No terminó: " + comando);
        }

        int codigo = proceso.exitValue();
        Charset nativo = Charset.forName(System.getProperty("native.encoding"));
        return new Salida(codigo, Files.readString(texto, nativo), Files.readString(error, nativo));
    }

    private static void esperar(int codigo, String error, Salida salida) {
        comprobar(salida.codigo() == codigo && salida.error().contains(error)
                && (codigo == 0 || salida.texto().isEmpty()), salida);
    }

    private static void comprobar(boolean condicion, Object detalle) {
        if (!condicion) {
            throw new AssertionError(detalle);
        }
    }
}
