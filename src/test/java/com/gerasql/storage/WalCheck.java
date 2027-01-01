package com.gerasql.storage;

import com.gerasql.Executor;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

// Simula cortes de luz en cada fase de una transacción. Ejecutar main
public class WalCheck {

    private static Path db;
    private static Path wal;

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gerasql");
        db = carpeta.resolve("prueba.db");
        wal = Path.of(db + "-wal");

        try {
            probar();
        } finally {
            Files.deleteIfExists(wal);
            Files.deleteIfExists(db);
            Files.deleteIfExists(Path.of(db + "-log1"));
            Files.deleteIfExists(Path.of(db + "-huellas"));
            Files.delete(carpeta);
        }

        System.out.println("OK");
    }

    private static void probar() throws Exception {

        try (Executor executor = abrir()) {
            sql(executor, "CREATE TABLE t (id INT, s TEXT)");
            for (int i = 0; i < 40; i++) {
                sql(executor, "INSERT INTO t VALUES (" + i + ", '" + "a".repeat(300) + "')");
            }
        }

        byte[] antes = Files.readAllBytes(db);
        String filasAntes = leer();

        // Esta transacción cambia varias páginas y añade otras nuevas
        try (Executor executor = abrir()) {
            sql(executor, "UPDATE t SET s = '" + "b".repeat(900) + "'");
        }

        byte[] despues = Files.readAllBytes(db);
        String filasDespues = leer();

        comprobar(!Files.exists(wal), "un cierre normal no deja WAL");

        Map<Integer, byte[]> cambios = new TreeMap<>();

        for (int p = 0; p < despues.length / Cifrado.BLOQUE; p++) {
            byte[] pagina = Arrays.copyOfRange(despues, p * Cifrado.BLOQUE, (p + 1) * Cifrado.BLOQUE);
            if ((p + 1) * Cifrado.BLOQUE > antes.length
                    || !Arrays.equals(pagina, Arrays.copyOfRange(antes, p * Cifrado.BLOQUE, (p + 1) * Cifrado.BLOQUE))) {
                cambios.put(p, pagina);
            }
        }

        comprobar(cambios.size() > 3, "la transacción debe tocar varias páginas");

        Files.write(db, antes);
        Wal escritor = new Wal(db);
        escritor.agregar(cambios.size(), cambios.entrySet().iterator());
        escritor.sincronizar();
        escritor.close();
        byte[] completo = Files.readAllBytes(wal);

        // Corte mientras se aplicaba al .db, incluso a mitad de una página: se completa
        for (int corte = 0; corte <= despues.length; corte += despues.length / 10 + 7) {
            byte[] mezcla = Arrays.copyOf(antes, Math.max(antes.length, corte));
            System.arraycopy(despues, 0, mezcla, 0, corte);
            iniciar(mezcla, completo);
            comprobar(Arrays.equals(Files.readAllBytes(db), despues), "debe rehacer la transacción, corte " + corte);
        }

        comprobar(leer().equals(filasDespues), "filas distintas tras rehacer");

        // Corte mientras se escribía el WAL: se descarta y queda lo anterior
        for (int corte = 0; corte < completo.length; corte += 500) {
            Files.write(wal, Arrays.copyOf(completo, corte));
            Wal lector = new Wal(db);
            comprobar(lector.recuperar().isEmpty(), "debe descartar el WAL cortado en " + corte);
            lector.close();
        }

        byte[] corrupto = completo.clone();
        corrupto[completo.length / 2] ^= 1;

        iniciar(antes, Arrays.copyOf(completo, completo.length / 2));
        comprobar(Arrays.equals(Files.readAllBytes(db), antes), "un WAL cortado no cambia el .db");
        iniciar(antes, corrupto);
        comprobar(leer().equals(filasAntes), "un WAL corrupto no cambia los datos");

        falsificados(antes);
        varias(antes);
        cambioDeContrasena();
    }

    // Varias transacciones en el WAL y un corte en cualquier punto: quedan las que se escribieron enteras
    private static void varias(byte[] antes) throws Exception {

        Files.write(db, antes);
        long[] fines = new long[6];
        byte[] completo;

        try (Executor executor = abrir()) {
            for (int i = 0; i < fines.length; i++) {
                sql(executor, "INSERT INTO t VALUES (" + (100 + i) + ", 'x')");
                fines[i] = Files.size(wal);
            }
            completo = Files.readAllBytes(wal);
        }

        for (long corte = 0; corte <= completo.length; corte += completo.length / 25) {

            iniciar(antes, Arrays.copyOf(completo, (int) corte));

            long limite = corte;
            long enteras = Arrays.stream(fines).filter(fin -> fin <= limite).count();
            comprobar(filas() == 40 + enteras, "corte en " + corte + ": hay " + filas() + " filas");
        }

        // Una transacción vieja después de las buenas no se vuelve a aplicar
        byte[] repetido = Arrays.copyOf(completo, completo.length * 2);
        System.arraycopy(completo, 0, repetido, completo.length, completo.length);
        iniciar(antes, repetido);
        comprobar(filas() == 46, "se aplicó una transacción vieja");
        Files.write(db, antes);
    }

    private static int filas() {
        return (int) leer().lines().skip(2).count();
    }

    // WAL con CRC correcto pero escritos por alguien sin la clave
    private static void falsificados(byte[] original) throws Exception {

        byte[] basura = new byte[Cifrado.BLOQUE];
        byte[] encabezado = Arrays.copyOf(original, Cifrado.BLOQUE);
        encabezado[40] ^= 1;

        for (byte[] falso : new byte[][]{
                falsificar(0x47574132, -1, basura),
                falsificar(0x47574132, 1, basura),
                falsificar(0x47574132, 0, encabezado),
                falsificar(0x47574131, 1, new byte[Page.SIZE])}) {

            iniciar(original, falso);
            comprobar(Arrays.equals(Files.readAllBytes(db), original), "un WAL falso no cambia el .db");
            comprobar(!Files.exists(wal), "un WAL falso se descarta");
        }
    }

    private static byte[] falsificar(int firma, int id, byte[] bloque) {

        byte[] registro = ByteBuffer.allocate(4 + bloque.length).putInt(id).put(bloque).array();
        CRC32 crc = new CRC32();
        crc.update(registro);

        return ByteBuffer.allocate(16 + registro.length)
                .putInt(firma).putInt(1).putLong(crc.getValue()).put(registro).array();
    }

    // Corte justo después de confirmar un cambio de contraseña
    private static void cambioDeContrasena() throws Exception {

        byte[] antes = Files.readAllBytes(db);

        try (Executor executor = abrir()) {
            sql(executor, "ALTER USER admin PASSWORD 'secreto-cambiado' REPLACE '" + new String(PASSWORD) + "'");
        }

        byte[] despues = Files.readAllBytes(db);

        Files.write(db, antes);
        Wal escritor = new Wal(db);
        Map<Integer, byte[]> cambios = new TreeMap<>(Map.of(
                0, Arrays.copyOf(despues, Cifrado.BLOQUE),
                1, Arrays.copyOfRange(despues, Cifrado.BLOQUE, 2 * Cifrado.BLOQUE)));
        escritor.agregar(cambios.size(), cambios.entrySet().iterator());
        escritor.close();

        try (Executor executor = new Executor(db)) {
            comprobar(!executor.iniciarSesion("admin", PASSWORD), "la contraseña anterior no debe servir");
            comprobar(executor.iniciarSesion("admin", "secreto-cambiado".toCharArray()), "la nueva debe servir");
        }

        comprobar(Arrays.equals(Files.readAllBytes(db), despues), "el cambio de contraseña se completa");
    }

    // Deja los archivos en ese estado e inicia sesión, que es cuando se recupera
    private static void iniciar(byte[] base, byte[] pendiente) throws Exception {
        Files.write(db, base);
        Files.write(wal, pendiente);
        abrir().close();
    }

    private static final char[] PASSWORD = "secreto-admin".toCharArray();

    private static Executor abrir() {

        Executor executor = new Executor(db);

        if (executor.sinUsuarios()) {
            executor.crearAdministrador("admin", PASSWORD);
        } else {
            comprobar(executor.iniciarSesion("admin", PASSWORD), "no se pudo iniciar sesión");
        }

        return executor;
    }

    private static String leer() {
        try (Executor executor = abrir()) {
            return sql(executor, "SELECT * FROM t ORDER BY id");
        }
    }

    private static String sql(Executor executor, String consulta) {
        return executor.execute(consulta);
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
