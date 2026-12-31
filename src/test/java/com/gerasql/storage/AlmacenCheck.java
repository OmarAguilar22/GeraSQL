package com.gerasql.storage;

import com.gerasql.Conexion;
import com.gerasql.Executor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

// Árbol B+, árbol de Merkle, caché pequeña, valores grandes y lecturas mientras se escribe. Ejecutar main
public class AlmacenCheck {

    private static final char[] PASSWORD = "secreto-admin".toCharArray();

    public static void main(String[] args) throws Exception {

        arbol();
        merkle();

        Path carpeta = Files.createTempDirectory("gerasql");

        // Con tan pocas páginas en memoria, casi todo se lee del disco
        Pager.maxCache = 8;

        try {
            valoresGrandes(carpeta.resolve("grandes.db"));
            lecturasDuranteEscrituras(carpeta.resolve("lecturas.db"));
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

    // Miles de operaciones al azar, comparadas con un TreeSet
    private static void arbol() {

        Map<Integer, Page> paginas = new HashMap<>();
        Deque<Integer> libres = new ArrayDeque<>();

        Paginas memoria = new Paginas() {
            @Override
            public Page pagina(int pageId) {
                return Page.soloLectura(paginas.get(pageId).bytes());
            }

            @Override
            public Page modificable(int pageId) {
                return paginas.get(pageId);
            }
        };

        ArbolB arbol = new ArbolB(memoria, () -> {
            int id = libres.isEmpty() ? paginas.size() : libres.pop();
            paginas.put(id, new Page(new byte[Page.SIZE]));
            return id;
        }, libres::push);

        int raiz = arbol.crear();
        TreeSet<byte[]> modelo = new TreeSet<>(Arrays::compareUnsigned);
        Random azar = new Random(7);

        // Crece, encoge y vuelve a crecer
        for (int i = 0; i < 60_000; i++) {

            boolean crecer = i / 20_000 != 1;

            if (modelo.isEmpty() || azar.nextInt(10) < (crecer ? 8 : 1)) {

                byte[] clave = new byte[azar.nextInt(50) == 0 ? ArbolB.MAX_CLAVE - azar.nextInt(20) : 1 + azar.nextInt(12)];
                azar.nextBytes(clave);

                if (modelo.add(clave)) {
                    arbol.insertar(raiz, clave);
                }

            } else {
                byte[] parecida = new byte[]{(byte) azar.nextInt(256)};
                byte[] clave = modelo.ceiling(parecida) != null ? modelo.ceiling(parecida) : modelo.first();
                modelo.remove(clave);
                arbol.borrar(raiz, clave);
            }

            if (i % 500 == 0) {
                byte[] a = {(byte) azar.nextInt(256)};
                byte[] b = {(byte) azar.nextInt(256)};
                List<byte[]> esperadas = new ArrayList<>(modelo.tailSet(a, true));
                esperadas.removeIf(c -> Arrays.compareUnsigned(c, b) > 0 && c[0] != b[0]);
                iguales(arbol.rango(raiz, a, b), esperadas);
            }
        }

        iguales(arbol.rango(raiz, new byte[0], new byte[0]), new ArrayList<>(modelo));

        for (byte[] clave : modelo) {
            arbol.borrar(raiz, clave);
        }

        comprobar(!arbol.rango(raiz, new byte[0], new byte[0]).hasNext(), "debía quedar vacío");
        arbol.eliminar(raiz);
        comprobar(libres.size() == paginas.size(), "se perdieron páginas");
    }

    private static void iguales(Iterator<byte[]> claves, List<byte[]> esperadas) {
        for (byte[] esperada : esperadas) {
            comprobar(claves.hasNext() && Arrays.equals(claves.next(), esperada), "clave distinta en el árbol");
        }
        comprobar(!claves.hasNext(), "sobran claves en el árbol");
    }

    // Cambiar una huella da lo mismo que calcular el árbol entero
    private static void merkle() {

        List<byte[]> huellas = new ArrayList<>();
        Merkle merkle = new Merkle(huellas);
        Random azar = new Random(3);

        for (int i = 0; i < 300; i++) {

            byte[] huella = new byte[32];
            azar.nextBytes(huella);

            int id = azar.nextBoolean() || huellas.isEmpty() ? huellas.size() : azar.nextInt(huellas.size());

            if (id == huellas.size()) {
                huellas.add(huella);
            } else {
                huellas.set(id, huella);
            }

            byte[] anterior = merkle.raiz();
            merkle.poner(id, huella);
            comprobar(!Arrays.equals(anterior, merkle.raiz()), "la raíz debía cambiar");
            comprobar(Arrays.equals(merkle.raiz(), new Merkle(huellas).raiz()), "raíz distinta con " + huellas.size());
        }
    }

    private static void valoresGrandes(Path db) throws Exception {

        String grande = "ñ€😀".repeat(30_000);

        try (Executor executor = abrir(db)) {

            executor.execute("CREATE TABLE g (id INT PRIMARY KEY, a TEXT, b TEXT)");
            executor.execute("INSERT INTO g VALUES (1, '" + grande + "', 'corto')");
            executor.execute("INSERT INTO g VALUES (2, '" + "x".repeat(3500) + "', '" + "y".repeat(3500) + "')");
            executor.execute("CREATE INDEX por_a ON g (a)");

            // Dos textos que solo se distinguen al final no se confunden en el índice
            executor.execute("INSERT INTO g VALUES (3, '" + grande + "!', NULL)");
            comprobar(ids(executor, "SELECT id FROM g WHERE a = '" + grande + "'").equals("1"), "búsqueda de un texto largo");

            // Deshacer una transacción recupera el valor entero
            executor.execute("BEGIN");
            executor.execute("UPDATE g SET a = 'nuevo'");
            executor.execute("DELETE FROM g WHERE id = 1");
            executor.execute("ROLLBACK");
        }

        try (Executor executor = abrir(db)) {
            comprobar(executor.execute("SELECT a FROM g WHERE id = 1").contains(grande), "el valor grande cambió");
            comprobar(ids(executor, "SELECT id FROM g WHERE b = '" + "y".repeat(3500) + "'").equals("2"), "dos valores grandes");
        }

        long antes = Files.size(db);

        // Las páginas de lo borrado se reutilizan
        try (Executor executor = abrir(db)) {
            for (int i = 0; i < 10; i++) {
                executor.execute("DELETE FROM g WHERE id = 1");
                executor.execute("INSERT INTO g VALUES (1, '" + grande + "', 'corto')");
            }
        }

        comprobar(Files.size(db) <= antes + 3 * Cifrado.BLOQUE, "el archivo creció de " + antes + " a " + Files.size(db));
    }

    // Quien escribe mueve cantidades entre filas: cualquier lectura debe ver siempre la misma suma
    private static void lecturasDuranteEscrituras(Path db) throws Exception {

        try (Executor executor = abrir(db)) {

            executor.execute("CREATE TABLE c (id INT PRIMARY KEY, n INT, s TEXT)");
            executor.execute("BEGIN");
            for (int i = 0; i < 200; i++) {
                executor.execute("INSERT INTO c VALUES (" + i + ", 10, '" + "x".repeat(300) + "')");
            }
            executor.execute("COMMIT");

            AtomicBoolean seguir = new AtomicBoolean(true);
            AtomicReference<Throwable> error = new AtomicReference<>();
            List<Thread> lectores = new ArrayList<>();
            int[] lecturas = new int[4];

            for (int k = 0; k < lecturas.length; k++) {

                int lector = k;
                var sesion = executor.abrirSesion("admin", PASSWORD);

                lectores.add(new Thread(() -> {
                    try {
                        while (seguir.get()) {
                            String suma = ids(sesion, lector % 2 == 0 ? "SELECT SUM(n) FROM c"
                                    : "SELECT SUM(n) FROM c WHERE id >= 0 AND id <= 199");
                            comprobar(suma.equals("2000"), "un lector vio " + suma);
                            lecturas[lector]++;
                        }
                    } catch (Throwable e) {
                        error.set(e);
                    }
                }));
            }

            lectores.forEach(Thread::start);

            Random azar = new Random(5);
            long fin = System.nanoTime() + 8_000_000_000L;
            int transacciones = 0;

            // Textos largos para que el WAL pase varias veces al archivo
            while (System.nanoTime() < fin && error.get() == null) {
                String texto = "z".repeat(azar.nextInt(3000));
                executor.execute("BEGIN");
                executor.execute("UPDATE c SET n = n - 1, s = '" + texto + "' WHERE id = " + azar.nextInt(200));
                executor.execute("UPDATE c SET n = n + 1 WHERE id = " + azar.nextInt(200));
                executor.execute(azar.nextInt(5) == 0 ? "ROLLBACK" : "COMMIT");
                transacciones++;
            }

            seguir.set(false);

            for (Thread lector : lectores) {
                lector.join();
            }

            if (error.get() != null) {
                throw new AssertionError(error.get());
            }

            comprobar(transacciones > 50 && Arrays.stream(lecturas).allMatch(n -> n > 5),
                    "poca actividad: " + transacciones + " y " + Arrays.toString(lecturas));
        }

        try (Executor executor = abrir(db)) {
            comprobar(ids(executor, "SELECT SUM(n) FROM c").equals("2000"), "la suma cambió al volver a abrir");
        }
    }

    private static Executor abrir(Path db) {

        Executor executor = new Executor(db);

        if (executor.sinUsuarios()) {
            executor.crearAdministrador("admin", PASSWORD);
        } else {
            comprobar(executor.iniciarSesion("admin", PASSWORD), "no se pudo iniciar sesión");
        }

        return executor;
    }

    private static String ids(Conexion conexion, String consulta) {
        return String.join(",", conexion.execute(consulta).lines().skip(2).map(String::strip).toList());
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
