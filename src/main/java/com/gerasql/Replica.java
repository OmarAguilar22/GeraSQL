package com.gerasql;

import com.gerasql.storage.Pager;

import javax.net.ssl.SSLSocket;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

// Una copia que sigue a otro servidor y solo admite consultas. Al conectarse dice el resumen de cada una de sus páginas
// y recibe las que son distintas; después, las que cambian. Las guarda con su propia llave, como una transacción más.
// shortcut: no hay relevo automático, para que la copia pase a ser la principal hay que quitarle su archivo .replica
class Replica {

    // Cada cuánto se avisa de que la conexión sigue viva aunque nada cambie
    private static final int LATIDO = 10_000;

    private static final int MAX_PAGINAS = 1 << 24;

    private static final List<String> DATOS = List.of("PRIMARIO", "HUELLA", "CLAVE_DE_RED", "USUARIO", "PASSWORD");

    // Corta la conexión si la otra parte tarda demasiado en leer
    interface Envio {
        void hacer(Accion accion) throws IOException;
    }

    interface Accion {
        void hacer() throws IOException;
    }

    private Replica() {
    }

    // El lado de la principal. Solo termina con un error
    static void enviar(Executor.Sesion sesion, Pager pager, Canal canal, Envio envio) throws IOException {

        DataInputStream entrada = canal.entrada();
        DataOutputStream salida = canal.salida();
        byte[][] huellas = new byte[1][];

        envio.hacer(() -> {

            int paginas = entrada.readInt();

            if (paginas < 0 || paginas > MAX_PAGINAS) {
                throw new IOException("Mensaje demasiado largo");
            }

            huellas[0] = new byte[paginas * Pager.HUELLA];
            entrada.readFully(huellas[0]);
        });

        long desde = -1;

        while (true) {

            // Pudo dejar de ser administrador
            sesion.exigirAdmin();

            try (Pager.Instantanea foto = pager.instantanea()) {

                List<Integer> paginas = desde < 0 ? foto.distintas(huellas[0]) : foto.cambiadas(desde);
                boolean catalogo = desde < 0 || foto.versionCatalogo() > desde;

                for (int i = 0; i <= paginas.size(); i += 1000) {

                    List<Integer> trozo = paginas.subList(i, Math.min(i + 1000, paginas.size()));
                    boolean primero = i == 0;

                    envio.hacer(() -> {

                        if (primero) {
                            salida.writeInt(paginas.size());
                            salida.writeBoolean(catalogo);
                        }

                        for (int pagina : trozo) {
                            salida.writeInt(pagina);
                            salida.write(foto.bytes(pagina));
                        }

                        salida.flush();
                    });
                }

                huellas[0] = null;
                desde = foto.commit();
            }

            // shortcut: mira cada 50 ms si hay algo nuevo, avisar al confirmar si alguna vez importa ese retraso
            try {
                for (int i = 0; i < LATIDO / 50 && pager.ultimoDurable() == desde; i++) {
                    Thread.sleep(50);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
    }

    // El lado de la copia. configuracion: el archivo con los DATOS, uno por línea
    static void seguir(Executor executor, Path base, Path configuracion) throws IOException {

        Map<String, String> datos = Files.readAllLines(configuracion).stream().filter(linea -> linea.contains("="))
                .collect(Collectors.toMap(linea -> linea.substring(0, linea.indexOf('=')).strip(),
                        linea -> linea.substring(linea.indexOf('=') + 1).strip()));

        for (String dato : DATOS) {
            if (datos.getOrDefault(dato, "").isEmpty()) {
                throw new IllegalArgumentException("Falta " + dato + " en " + configuracion);
            }
        }

        if (Main.direccion(datos.get("PRIMARIO")) == null) {
            throw new IllegalArgumentException("PRIMARIO debe ser IP:PUERTO en " + configuracion);
        }

        // Seguir a otro borra lo que hay. Solo se admite una base vacía o que ya era una copia
        if (!Files.exists(marca(base))) {
            executor.vaciarParaReplica();
            Files.createFile(marca(base));
        }

        executor.setReplica();

        Thread hilo = new Thread(() -> {
            while (!executor.isFallido()) {

                try {
                    recibir(executor, datos);
                } catch (IOException | RuntimeException e) {
                    System.err.println("La copia no está al día, se volverá a conectar: " + e.getMessage());
                }

                try {
                    Thread.sleep(LATIDO / 2);
                } catch (InterruptedException e) {
                    return;
                }
            }

            // El sistema lo vuelve a iniciar
            System.err.println("Error de escritura: el servidor se detiene");
            Runtime.getRuntime().halt(2);
        }, "replica");

        hilo.setDaemon(true);
        hilo.start();
    }

    private static Path marca(Path base) {
        return Path.of(base + "-replica");
    }

    // Ya no sigue a nadie: desde ahora sus datos son propios
    static void dejar(Path base) throws IOException {
        Files.deleteIfExists(marca(base));
    }

    private static void recibir(Executor executor, Map<String, String> datos) throws IOException {

        try (SSLSocket socket = Tls.conectar(Main.direccion(datos.get("PRIMARIO")), datos.get("HUELLA"))) {

            socket.setSoTimeout(6 * LATIDO);

            Canal canal = ClaveDeRed.canal(
                    socket, socket.getInputStream(), socket.getOutputStream(), datos.get("CLAVE_DE_RED"), false);

            canal.enviar(Canal.SALUDO_REPLICA);
            canal.enviar(datos.get("USUARIO"));
            canal.enviar(datos.get("PASSWORD"));

            Canal.Respuesta respuesta = canal.recibirRespuesta(parte -> { });

            if (!respuesta.correcta()) {
                throw new IOException(respuesta.texto().isEmpty() ? "usuario o contraseña incorrectos" : respuesta.texto());
            }

            byte[] huellas = executor.huellas();
            canal.salida().writeInt(huellas.length / Pager.HUELLA);
            canal.salida().write(huellas);
            canal.salida().flush();

            System.out.println("Copiando de " + datos.get("PRIMARIO"));

            while (true) {
                executor.copiar(canal.entrada());
            }
        }
    }
}
