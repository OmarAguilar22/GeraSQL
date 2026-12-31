package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

// Mide operaciones por segundo con varios clientes conectados al servidor. No es una prueba. Ejecutar main
public class CargaCheck {

    private static final int FILAS = 20_000;
    private static final long DURACION = Duration.ofMillis(2500).toNanos();

    private static Path socket;

    private interface Tarea {
        void hacer(Cliente cliente, int hilo, int vuelta);
    }

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gsql");
        Path db = carpeta.resolve("b.db");
        Path llave = carpeta.resolve("llave");

        socket = carpeta.resolve("s");

        try {

            try (Executor executor = SqlCheck.abrir(db)) {
                executor.execute("CREATE TABLE t (id INT PRIMARY KEY, g INT, s TEXT)");
                executor.execute("CREATE TABLE n (id INT PRIMARY KEY, s TEXT)");
                executor.execute("CREATE PROCEDURE llenar(n INT) AS BEGIN DECLARE i INT = 0; WHILE i < n DO "
                        + "INSERT INTO t VALUES (i, i / 10, '" + "x".repeat(100) + "'); SET i = i + 1; END WHILE; END");
                executor.execute("CALL llenar(" + FILAS + ")");
                executor.crearLlaveServidor(llave);
            }

            long inicio = System.nanoTime();
            Executor executor = new Executor(db, carpeta.resolve("testigo"));
            executor.abrirConLlave(Files.readString(llave).toCharArray());

            Servidor servidor = new Servidor(executor, socket, Duration.ofMinutes(1), Duration.ofSeconds(30));
            Thread hilo = new Thread(() -> {
                try {
                    servidor.atender();
                } catch (java.io.IOException e) {
                    e.printStackTrace();
                }
            });
            hilo.start();

            try (Cliente cliente = conectar()) {
                cliente.execute("SELECT s FROM t WHERE id = 5");
                System.out.printf("abrir y primera consulta: %d ms%n", (System.nanoTime() - inicio) / 1_000_000);
                cliente.execute("SELECT COUNT(*) FROM t");
                medir("rango por clave, 1 cliente", 1, 0, (c, h, v) ->
                        c.execute("SELECT id FROM t WHERE id > " + v % FILAS + " AND id < " + (v % FILAS + 20)));
            }

            for (int clientes : new int[]{1, 10, 40}) {
                medir("leer por clave, " + clientes, clientes, 0, (c, h, v) ->
                        c.execute("SELECT s FROM t WHERE id = " + (h * 7919 + v) % FILAS));
                medir("insertar, " + clientes, clientes, 0, (c, h, v) ->
                        c.execute("INSERT INTO n VALUES (" + (clientes * 10_000_000 + h * 100_000 + v) + ", 'x')"));
            }

            medir("leer, 10 con 4 escribiendo", 10, 4, (c, h, v) ->
                    c.execute("SELECT s FROM t WHERE id = " + (h * 7919 + v) % FILAS));

            servidor.close();
            hilo.join();

        } finally {
            try (var archivos = Files.list(carpeta)) {
                for (Path archivo : archivos.toList()) {
                    Files.delete(archivo);
                }
            }
            Files.delete(carpeta);
        }
    }

    private static Cliente conectar() {
        Cliente cliente = new Cliente(socket);
        if (!cliente.iniciarSesion("admin", "secreto-admin")) {
            throw new AssertionError("no pudo entrar");
        }
        return cliente;
    }

    // escritores: hilos adicionales que actualizan filas, sin contar en el resultado
    private static void medir(String nombre, int clientes, int escritores, Tarea tarea) throws Exception {

        List<Cliente> conexiones = new ArrayList<>();
        List<Thread> hilos = new ArrayList<>();
        AtomicLong total = new AtomicLong();
        AtomicLong peor = new AtomicLong();

        for (int i = 0; i < clientes + escritores; i++) {
            conexiones.add(conectar());
        }

        long inicio = System.nanoTime();

        for (int i = 0; i < clientes + escritores; i++) {

            int h = i;
            Cliente cliente = conexiones.get(i);

            hilos.add(new Thread(() -> {
                for (int v = 0; System.nanoTime() - inicio < DURACION; v++) {

                    long antes = System.nanoTime();

                    if (h < clientes) {
                        tarea.hacer(cliente, h, v);
                        total.incrementAndGet();
                        peor.accumulateAndGet(System.nanoTime() - antes, Math::max);
                    } else {
                        cliente.execute("UPDATE t SET g = g + 1 WHERE id = " + (h * 100 + v % 100));
                    }
                }
            }));
        }

        hilos.forEach(Thread::start);

        for (Thread hilo : hilos) {
            hilo.join();
        }

        double segundos = (System.nanoTime() - inicio) / 1e9;
        System.out.printf("%-30s %8.0f op/s   la más lenta %d ms%n", nombre, total.get() / segundos, peor.get() / 1_000_000);
        conexiones.forEach(Cliente::close);
    }
}
