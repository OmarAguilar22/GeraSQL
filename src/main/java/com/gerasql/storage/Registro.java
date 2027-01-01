package com.gerasql.storage;

import com.gerasql.parser.dto.Column;
import com.gerasql.storage.StorageEngine.Ubicacion;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.regex.Pattern;

// Quién ejecutó qué y cuándo. Se lee como la tabla SYS_LOG, pero está en dos archivos aparte, cifrados: al llenarse
// uno se sigue en el otro, borrando lo que tenía.
// Archivo: número de secuencia (8) y anotaciones [ longitud (4) | llave (4) | nonce (12) | cifrado ].
// shortcut: una anotación sobrevive si se cierra el programa, pero no siempre a un corte de luz
public class Registro implements AutoCloseable {

    public static final String TABLA = "SYS_LOG";

    // Las claves con las que se cifró, en la base. La última es la que se usa
    public static final String LLAVES = "SYS_LOG_LLAVES";

    public static final List<Column> COLUMNAS = List.of(
            new Column("MOMENTO", "TIMESTAMPTZ"),
            new Column("USUARIO", "TEXT"),
            new Column("DURACION_MS", "DECIMAL(15,3)"),
            new Column("ERROR", "TEXT"),
            new Column("CONSULTA", "TEXT")
    );

    public static final List<Column> COLUMNAS_LLAVES = List.of(new Column("ID", "INT"), new Column("LLAVE", "BLOB"));

    // De cada archivo. Los checks lo cambian
    static long maximo = 64L << 20;

    // Solo lo decide quien arranca el programa. Lo ya anotado se sigue pudiendo leer. Los checks lo cambian
    static boolean activo = !"no".equalsIgnoreCase(System.getenv("GERASQL_REGISTRO"));

    private static final int MAX_TEXTO = 10_000;
    private static final int CABECERA = 8;
    private static final int NONCE = 12;
    private static final int TAG = 16;

    private static final SecureRandom AZAR = new SecureRandom();

    private static final Pattern USUARIO = Pattern.compile("(?is)^\\s*((?:CREATE|ALTER)\\s+USER\\s+\\S+).*");
    private static final Pattern PASSWORD = Pattern.compile("(?is)\\bPASSWORD\\b.*");
    private static final Pattern CIFRADO = Pattern.compile("(?i)\\b(EN|DE)CRYPT\\b");

    // Una comilla suelta en un comentario no empieza un texto. Una comilla doble cuenta como dos textos seguidos: también quedan ocultos
    private static final Pattern TEXTO = Pattern.compile(
            "(?s)/\\*.*?\\*/|(?<![\\p{L}\\p{Nd}_])[Ee]'(?:[^'\\\\]|\\\\.)*+'?|'[^']*+'?");

    private final Path base;
    private final RandomAccessFile[] archivos = new RandomAccessFile[2];
    private final long[] secuencias = new long[2];
    private final long[] fines = new long[2];
    private int actual;

    private final TreeMap<Integer, SecretKeySpec> llaves = new TreeMap<>();

    public Registro(Path baseDeDatos) {
        base = baseDeDatos;
    }

    public static byte[] nuevaLlave() {
        byte[] llave = new byte[32];
        AZAR.nextBytes(llave);
        return llave;
    }

    // Se puede repetir cuando cambian las llaves
    public synchronized void abrir(Map<Integer, byte[]> nuevas) {

        nuevas.forEach((id, llave) -> llaves.put(id, new SecretKeySpec(llave, "AES")));

        if (archivos[0] != null) {
            return;
        }

        try {

            abrirArchivo(0);

            if (Files.exists(ruta(1))) {
                abrirArchivo(1);
            }

            actual = secuencias[1] > secuencias[0] ? 1 : 0;

            if (secuencias[actual] == 0) {
                empezar(actual, 1);
            }

        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo abrir el registro de consultas: " + e.getMessage(), e);
        }
    }

    // Al empezar a copiar otra base: lo anotado estaba cifrado con llaves que ya no estarán
    public synchronized void vaciar() {
        try {

            long ultima = Math.max(secuencias[0], secuencias[1]);

            if (archivos[1] != null) {
                empezar(1, ultima + 1);
            }

            empezar(0, ultima + 2);
            llaves.clear();

        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo vaciar el registro de consultas: " + e.getMessage(), e);
        }
    }

    private Path ruta(int i) {
        return Path.of(base + "-log" + (i + 1));
    }

    private void abrirArchivo(int i) throws IOException {

        archivos[i] = Pager.abrirPrivado(ruta(i));

        // Recorre las longitudes hasta la última anotación entera
        try (DataInputStream entrada = new DataInputStream(
                new BufferedInputStream(new FileInputStream(ruta(i).toFile()), 1 << 16))) {

            long total = archivos[i].length();

            if (total < CABECERA) {
                return;
            }

            secuencias[i] = entrada.readLong();
            fines[i] = CABECERA;

            while (total - fines[i] >= 4) {

                int longitud = entrada.readInt();

                if (!esLongitud(longitud, total - fines[i])) {
                    break;
                }

                entrada.skipNBytes(longitud);
                fines[i] += 4 + longitud;
            }
        }

        archivos[i].setLength(fines[i]);
    }

    private static boolean esLongitud(int longitud, long quedan) {
        return longitud > 4 + NONCE + TAG && longitud <= quedan - 4;
    }

    private void empezar(int i, long secuencia) throws IOException {

        if (archivos[i] == null) {
            archivos[i] = Pager.abrirPrivado(ruta(i));
        }

        archivos[i].setLength(0);
        archivos[i].seek(0);
        archivos[i].writeLong(secuencia);
        secuencias[i] = secuencia;
        fines[i] = CABECERA;
        actual = i;
    }

    // error es null si terminó bien. No falla: la instrucción ya se ejecutó
    public void anotar(Instant momento, String usuario, long nanosegundos, String error, String sql) {

        if (!activo) {
            return;
        }

        String visible = ocultar(sql);

        // El mensaje también podría contener lo que se ocultó
        String motivo = error == null || visible.equals(sql) || visible.equals(recortar(sql)) ? error : "(detalle oculto)";

        try {

            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream salida = new DataOutputStream(bytes);

            salida.writeLong(ChronoUnit.MICROS.between(Instant.EPOCH, momento));
            salida.writeLong(nanosegundos / 1000);

            for (String texto : new String[]{usuario, motivo == null ? null : recortar(motivo), visible}) {
                byte[] partes = texto == null ? null : texto.getBytes(StandardCharsets.UTF_8);
                salida.writeInt(partes == null ? -1 : partes.length);
                salida.write(partes == null ? new byte[0] : partes);
            }

            agregar(bytes.toByteArray());

        } catch (IOException | GeneralSecurityException e) {
            System.err.println("No se pudo anotar la consulta en el registro: " + e.getMessage());
        }
    }

    private synchronized void agregar(byte[] datos) throws IOException, GeneralSecurityException {

        if (archivos[0] == null) {
            return;
        }

        int longitud = 4 + NONCE + datos.length + TAG;

        if (fines[actual] + 4 + longitud > maximo && fines[actual] > CABECERA) {
            empezar(1 - actual, secuencias[actual] + 1);
        }

        byte[] nonce = new byte[NONCE];
        AZAR.nextBytes(nonce);

        byte[] cifrado = aes(Cipher.ENCRYPT_MODE, llaves.lastKey(), nonce, actual, fines[actual]).doFinal(datos);

        archivos[actual].seek(fines[actual]);
        archivos[actual].write(ByteBuffer.allocate(4 + longitud)
                .putInt(longitud).putInt(llaves.lastKey()).put(nonce).put(cifrado).array());
        fines[actual] += 4 + longitud;
    }

    // Con su posición como dato autenticado, no se pueden cambiar de orden ni mezclar
    private Cipher aes(int modo, int llave, byte[] nonce, int i, long posicion) throws GeneralSecurityException {

        if (!llaves.containsKey(llave)) {
            throw new GeneralSecurityException("Falta la llave " + llave);
        }

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(modo, llaves.get(llave), new GCMParameterSpec(TAG * 8, nonce));
        cipher.updateAAD(ByteBuffer.allocate(16).putLong(secuencias[i]).putLong(posicion).array());

        return cipher;
    }

    // Quita contraseñas, claves privadas y lo que se va a cifrar
    static String ocultar(String sql) {

        // Antes de recortar: la palabra puede estar al final
        boolean cifra = CIFRADO.matcher(sql).find();
        String texto = USUARIO.matcher(recortar(sql)).replaceFirst("$1 ***");

        texto = PASSWORD.matcher(texto).replaceFirst("PASSWORD ***");

        return cifra ? TEXTO.matcher(texto).replaceAll("'***'") : texto;
    }

    private static String recortar(String texto) {
        return texto.length() <= MAX_TEXTO ? texto : texto.substring(0, MAX_TEXTO) + "…";
    }

    // =====================================
    // LECTURA
    // =====================================

    synchronized long estimarFilas() {
        return Math.max(1, (fines[0] + fines[1]) / 200);
    }

    // De la más antigua a la más reciente, hasta la última que hay ahora
    synchronized Iterable<Ubicacion> filas() {

        int[] orden = {1 - actual, actual};
        long[] secuenciasLeidas = secuencias.clone();
        long[] hasta = fines.clone();

        return () -> new Iterator<>() {

            private int k;
            private long posicion = CABECERA;
            private int numero;
            private Row siguiente;

            @Override
            public boolean hasNext() {

                while (siguiente == null && k < 2) {

                    int i = orden[k];
                    byte[] anotacion = posicion < hasta[i] ? leer(i, secuenciasLeidas[i], posicion) : null;

                    if (anotacion == null) {
                        k++;
                        posicion = CABECERA;
                        continue;
                    }

                    siguiente = descifrar(i, secuenciasLeidas[i], posicion, anotacion);
                    posicion += 4 + anotacion.length;
                }

                return siguiente != null;
            }

            @Override
            public Ubicacion next() {

                if (!hasNext()) {
                    throw new NoSuchElementException();
                }

                Row fila = siguiente;
                siguiente = null;
                numero++;

                // No está en una página, pero cada fila necesita una posición distinta
                return new Ubicacion(numero >>> 15, numero & 0x7FFF, fila);
            }
        };
    }

    // null si mientras tanto se empezó de nuevo ese archivo
    private synchronized byte[] leer(int i, long secuencia, long posicion) {

        if (secuencias[i] != secuencia) {
            return null;
        }

        try {
            archivos[i].seek(posicion);
            byte[] anotacion = new byte[archivos[i].readInt()];
            archivos[i].readFully(anotacion);
            return anotacion;
        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo leer el registro de consultas: " + e.getMessage(), e);
        }
    }

    private synchronized Row descifrar(int i, long secuencia, long posicion, byte[] anotacion) {

        try {

            if (secuencias[i] == secuencia) {

                ByteBuffer partes = ByteBuffer.wrap(anotacion);
                int llave = partes.getInt();
                byte[] nonce = new byte[NONCE];
                partes.get(nonce);

                DataInputStream entrada = new DataInputStream(new ByteArrayInputStream(
                        aes(Cipher.DECRYPT_MODE, llave, nonce, i, posicion)
                                .doFinal(anotacion, partes.position(), partes.remaining())));

                Instant momento = Instant.EPOCH.plus(entrada.readLong(), ChronoUnit.MICROS);
                BigDecimal duracion = BigDecimal.valueOf(entrada.readLong(), 3);
                String usuario = leerTexto(entrada);
                String error = leerTexto(entrada);

                return new Row(Arrays.asList(momento, usuario, duracion, error, leerTexto(entrada)));
            }

        } catch (IOException | GeneralSecurityException e) {
            // Se muestra que ahí había algo
        }

        return new Row(Arrays.asList(null, null, null, null, "(anotación dañada)"));
    }

    private static String leerTexto(DataInputStream entrada) throws IOException {
        int longitud = entrada.readInt();
        return longitud == -1 ? null : new String(entrada.readNBytes(longitud), StandardCharsets.UTF_8);
    }

    @Override
    public synchronized void close() throws IOException {
        for (RandomAccessFile archivo : archivos) {
            if (archivo != null) {
                archivo.close();
            }
        }
        Arrays.fill(archivos, null);
    }
}
