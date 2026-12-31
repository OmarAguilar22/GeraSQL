package com.gerasql.storage;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

// Transacciones una tras otra: [ firma | número de bloques | CRC32 ] y luego [ id | bloque ]...
// El CRC32 detecta escrituras a medias; que sea auténtico lo comprueba Pager al iniciar sesión
class Wal implements AutoCloseable {

    private static final int FIRMA_SIN_CIFRAR = 0x47574131; // "GWA1"
    private static final int FIRMA = 0x47574132; // "GWA2"
    private static final int HEADER = 16;
    private static final int REGISTRO = 4 + Cifrado.BLOQUE;

    private final Path ruta;
    private final RandomAccessFile archivo;
    private final FileChannel canal;

    // Dónde empieza la siguiente transacción
    private long fin;

    Wal(Path baseDeDatos) throws IOException {
        ruta = Path.of(baseDeDatos + "-wal");
        archivo = Pager.abrirPrivado(ruta);
        canal = archivo.getChannel();
    }

    long tamano() {
        return fin;
    }

    // Añade una transacción y devuelve la posición de cada bloque. No está confirmada hasta llamar a sincronizar
    Map<Integer, Long> agregar(Map<Integer, byte[]> bloques) throws IOException {

        Map<Integer, Long> posiciones = new TreeMap<>();
        CRC32 crc = new CRC32();
        long posicion = fin + HEADER;

        // Los bloques se juntan para no hacer una escritura por cada uno
        ByteBuffer salida = ByteBuffer.allocate(Math.min(bloques.size(), 64) * REGISTRO);

        for (Map.Entry<Integer, byte[]> bloque : bloques.entrySet()) {

            if (salida.remaining() < REGISTRO) {
                posicion = escribir(salida, posicion);
            }

            posiciones.put(bloque.getKey(), posicion + salida.position() + 4);
            crc.update(salida.array(), salida.putInt(bloque.getKey()).put(bloque.getValue()).position() - REGISTRO, REGISTRO);
        }

        posicion = escribir(salida, posicion);
        escribir(ByteBuffer.allocate(HEADER).putInt(FIRMA).putInt(bloques.size()).putLong(crc.getValue()), fin);
        fin = posicion;

        return posiciones;
    }

    private long escribir(ByteBuffer salida, long posicion) throws IOException {

        salida.flip();

        while (salida.hasRemaining()) {
            posicion += canal.write(salida, posicion);
        }

        salida.clear();

        return posicion;
    }

    // Al volver, lo agregado sobrevive a un corte de luz
    void sincronizar() throws IOException {
        canal.force(false);
    }

    byte[] leer(long posicion) throws IOException {
        return Pager.leer(canal, posicion, Cifrado.BLOQUE);
    }

    // Cómo quedan las páginas tras todas las transacciones completas; vacío si no hay ninguna
    Map<Integer, byte[]> recuperar() throws IOException {

        Map<Integer, byte[]> paginas = new TreeMap<>();
        long posicion = 0;

        while (true) {

            Map<Integer, byte[]> transaccion = leerTransaccion(posicion);

            // Tras vaciar el archivo podrían reaparecer transacciones viejas: su número no sería el siguiente
            if (transaccion.isEmpty() || !paginas.isEmpty() && !esSiguiente(paginas.get(0), transaccion.get(0))) {
                return paginas;
            }

            paginas.putAll(transaccion);
            posicion += HEADER + (long) transaccion.size() * (4 + transaccion.values().iterator().next().length);
        }
    }

    private static boolean esSiguiente(byte[] anterior, byte[] encabezado) {
        return anterior != null && encabezado != null
                && Cifrado.contador(encabezado) == Cifrado.contador(anterior) + 1;
    }

    private Map<Integer, byte[]> leerTransaccion(long inicio) throws IOException {

        if (archivo.length() < inicio + HEADER) {
            return Map.of();
        }

        archivo.seek(inicio);

        int firma = archivo.readInt();
        int numPaginas = archivo.readInt();
        long esperado = archivo.readLong();

        // Un WAL de la versión sin cifrar puede seguir pendiente al actualizar
        int bloque = firma == FIRMA_SIN_CIFRAR ? Page.SIZE : Cifrado.BLOQUE;

        if (firma != FIRMA && firma != FIRMA_SIN_CIFRAR || numPaginas < 0
                || archivo.length() < inicio + HEADER + (long) numPaginas * (4 + bloque)) {
            return Map.of();
        }

        Map<Integer, byte[]> paginas = new TreeMap<>();
        CRC32 crc = new CRC32();

        for (int i = 0; i < numPaginas; i++) {

            byte[] registro = new byte[4 + bloque];
            archivo.readFully(registro);
            crc.update(registro);

            ByteBuffer entrada = ByteBuffer.wrap(registro);
            int pageId = entrada.getInt();
            byte[] pagina = new byte[bloque];

            entrada.get(pagina);

            if (pageId < 0 || paginas.put(pageId, pagina) != null) {
                return Map.of();
            }
        }

        return crc.getValue() == esperado ? paginas : Map.of();
    }

    void vaciar() throws IOException {
        archivo.setLength(0);
        fin = 0;
    }

    // Un WAL con contenido se conserva para la próxima apertura
    @Override
    public void close() throws IOException {

        // Cerrar dos veces no es un error
        if (!canal.isOpen()) {
            return;
        }

        boolean vacio = archivo.length() == 0;

        archivo.close();

        if (vacio) {
            Files.deleteIfExists(ruta);
        }
    }
}
