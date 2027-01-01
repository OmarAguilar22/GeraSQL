package com.gerasql.storage;

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

// Archivo: el bloque 0 es el encabezado de Cifrado y la página N está cifrada en el bloque N + 1.
// Página 0: firma, nextFreePageId y el principio del Catalog.
//
// Cada commit añade sus páginas al WAL y el archivo no se toca hasta aplicarlo. Mientras tanto conviven varias
// versiones de una página: quien lee usa una foto de lo confirmado y nunca espera a quien escribe.
// Solo escribe un hilo a la vez; las instantáneas y confirmar se pueden usar desde cualquiera
public final class Pager implements Paginas, AutoCloseable {

    // Ranura del servidor. Ningún usuario se puede llamar así
    public static final String SERVIDOR = "#SERVIDOR";

    private static final int FIRMA = 0x47535131; // "GSQ1"

    private final Path ruta;
    private final RandomAccessFile archivo;
    private Wal wal;

    // Transacción del WAL sin aplicar: hasta iniciar sesión no se sabe si es auténtica
    private Map<Integer, byte[]> pendientes = Map.of();

    // Tras un error de escritura, la memoria y el disco pueden no coincidir
    private volatile boolean fallido;

    private static final String FALLIDO = "Hubo un error de escritura: cierra y vuelve a abrir la base de datos";

    private Cifrado cifrado = new Cifrado();

    // Cifrado antes de cambiar las ranuras o la clave; null si no hay cambios sin confirmar
    private Cifrado anterior;

    // Resumen de todas las páginas, para el sello
    private Merkle merkle = new Merkle(List.of());

    // Al cerrar bien se guardan las hojas de merkle en otro archivo, y al abrir basta con que coincidan con el sello.
    // Entonces cada página se compara con la suya al leerla; null si al abrir se comprobaron todas.
    // Una página que el WAL cambió ya no está aquí
    private byte[][] porComprobar;

    private static final int HOJA = 32;

    // Del resumen de una página
    public static final int HUELLA = 32;

    // null si no se usa
    private final Testigo testigo;

    // La que escribe directamente en el Pager. Las demás transacciones abiertas tienen la suya
    private final Escritura principal = new Escritura();
    private final Set<Escritura> abiertas = new HashSet<>();

    // Páginas sin confirmar que una transacción tiene en memoria; las demás van a un archivo temporal, cifradas.
    // La mitad que la caché. Se puede cambiar en las pruebas
    static int maxSucias = (int) Math.clamp(Runtime.getRuntime().maxMemory() / 8 / (Page.SIZE + 200), 128, 2_000_000);

    private RandomAccessFile temporal;
    private long finTemporal;
    private int usosTemporal;

    // Versión de una página que está en el WAL. commit crece con cada transacción; el archivo es el 0
    private record Version(long commit, long posicion, Cifrado cifrado, Version anterior) {
    }

    private final Map<Integer, Version> versiones = new ConcurrentHashMap<>();
    private volatile Cifrado cifradoArchivo;

    // Se toma para escribir solo al pasar el WAL al archivo
    private final ReentrantReadWriteLock aplicacion = new ReentrantReadWriteLock();

    // Páginas descifradas, de la usada hace más tiempo a la más reciente
    private record Clave(int pageId, long commit) {
    }

    // Un cuarto de la memoria. Se puede cambiar en las pruebas
    static int maxCache = (int) Math.clamp(Runtime.getRuntime().maxMemory() / 4 / (Page.SIZE + 200), 256, 4_000_000);

    private volatile Map<Clave, Page> cache = nuevaCache();

    // El WAL se aplica al archivo al pasar de este tamaño
    private static final long MAX_WAL = 16L << 20;
    private long siguienteAplicacion = MAX_WAL;

    // Tras cambiar la clave o el formato conviene no dejar lo anterior en el archivo
    private boolean aplicarYa;

    private record Confirmado(long commit, long catalogo) {
    }

    // Lo último que confirmó una transacción, lo último que está en el WAL y lo último que sobrevive a un corte de luz
    private volatile Confirmado escrito = new Confirmado(0, 0);
    private Confirmado enWal = escrito;
    private volatile Confirmado durable = escrito;

    // Páginas confirmadas que aún no están en el WAL. Quien tiene el turno solo las deja aquí: cifrarlas y escribirlas
    // juntas, sin el turno, evita repetir las que cambiaron varias transacciones
    private TreeMap<Integer, Page> porEscribir = new TreeMap<>();

    // Las que se están escribiendo
    private TreeMap<Integer, Page> escribiendo = new TreeMap<>();

    // El último commit que cambió cada página, desde que se abrió la base. Solo se cambia con el turno
    private final Map<Integer, Long> ultimoCambio = new ConcurrentHashMap<>();

    // Protege escrito, porEscribir y escribiendo
    private final Object cola = new Object();

    // Protege el WAL, merkle y el sello. Se puede pedir teniendo el turno, pero no al revés
    private final Object disco = new Object();

    // Lo tiene quien espera al disco. Aparte, para que mientras tanto otros escriban en el WAL. Se pide antes que disco
    private final Object sincronia = new Object();

    // El que selló lo que está en el WAL
    private Cifrado cifradoWal;

    // Cuántas instantáneas hay abiertas de cada commit
    private final TreeMap<Long, Integer> instantaneas = new TreeMap<>();

    public Pager(Path ruta, Path testigo) {

        this.ruta = ruta;
        try {

            archivo = abrirPrivado(ruta);

            try {
                abrir();
                this.testigo = testigo == null ? null : new Testigo(testigo);
            } catch (IOException | RuntimeException e) {
                cerrarArchivos();
                throw e;
            }

        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo abrir " + ruta + ": " + e.getMessage(), e);
        }
    }

    // Solo el dueño puede leer los archivos nuevos. En Windows se heredan los permisos de la carpeta
    static RandomAccessFile abrirPrivado(Path ruta) throws IOException {

        if (!Files.exists(ruta)) {
            crearPrivado(ruta);
        }

        return new RandomAccessFile(ruta.toFile(), "rw");
    }

    private static final Set<PosixFilePermission> SOLO_DUENO = PosixFilePermissions.fromString("rw-------");

    private static boolean esPosix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    private static void crearPrivado(Path ruta) throws IOException {
        if (esPosix()) {
            Files.createFile(ruta, PosixFilePermissions.asFileAttribute(SOLO_DUENO));
        } else {
            Files.createFile(ruta);
        }
    }

    private void abrir() throws IOException {

        // Dos procesos escribiendo a la vez corromperían el archivo
        if (archivo.getChannel().tryLock() == null) {
            throw new IllegalStateException("La base de datos está en uso: " + ruta);
        }

        Files.deleteIfExists(rutaTemporal());
        wal = new Wal(ruta);

        pendientes = wal.recuperar();

        boolean sinCifrar = pendientes.values().stream().anyMatch(b -> b.length == Page.SIZE);

        if (pendientes.isEmpty() || sinCifrar) {

            // En la versión sin cifrar no hay clave con la que comprobar nada
            if (sinCifrar && !estaCifrado()) {
                aplicar(pendientes);
            }

            pendientes = Map.of();
            wal.vaciar();
        }

        if (archivo.length() > 0 && !estaCifrado() && !esVersionSinCifrar() && !pendientes.containsKey(0)) {
            throw new IllegalStateException("No es una base de datos GeraSQL: " + ruta);
        }

        if (pendientes.containsKey(0)) {

            try {
                cifrado.cargar(pendientes.get(0));
                return;
            } catch (IllegalStateException e) {

                if (!estaCifrado()) {
                    throw e;
                }

                // Nadie con la clave pudo escribirlo
                pendientes = Map.of();
                wal.vaciar();
            }
        }

        cifrado = new Cifrado();

        if (estaCifrado()) {
            cifrado.cargar(leerBloque(0));
        }
    }

    private boolean estaCifrado() throws IOException {
        return archivo.length() >= 2 * Cifrado.BLOQUE && Cifrado.esFirma(firma());
    }

    private boolean esVersionSinCifrar() throws IOException {
        return archivo.length() >= Page.SIZE && archivo.length() % Page.SIZE == 0 && firma() == FIRMA;
    }

    private int firma() throws IOException {
        archivo.seek(0);
        return archivo.readInt();
    }

    private byte[] leerBloque(int id) throws IOException {
        return leer(archivo.getChannel(), (long) id * Cifrado.BLOQUE, Cifrado.BLOQUE);
    }

    // Varios hilos pueden leer a la vez: no usa la posición del archivo
    static byte[] leer(FileChannel canal, long posicion, int cantidad) throws IOException {

        ByteBuffer destino = ByteBuffer.allocate(cantidad);

        while (destino.hasRemaining()) {
            if (canal.read(destino, posicion + destino.position()) == -1) {
                throw new EOFException("El archivo termina antes de lo esperado");
            }
        }

        return destino.array();
    }

    // true si es una base nueva, o de la versión sin cifrar: hay que llamar a inicializar
    public boolean sinUsuarios() {
        return cifrado.sinRanuras();
    }

    // Prepara la primera transacción cifrada; quien llama debe confirmarla con commit.
    // Devuelve la ruta del respaldo sin cifrar, o null si la base es nueva
    public Path inicializar(String usuario, char[] password) {

        if (!sinUsuarios()) {
            throw new IllegalStateException("La base de datos ya tiene usuarios");
        }

        modificarCifrado();
        cifrado.nuevaLlave();
        cifrado.ponerRanura(usuario, password);

        try {

            if (archivo.length() > 0) {
                convertir();
                return respaldoSinCifrar();
            }

        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo convertir la base de datos: " + e.getMessage(), e);
        }

        Page catalogo = new Page(new byte[Page.SIZE]);

        catalogo.getDatos().putInt(0, FIRMA).putInt(4, 1);
        principal.poner(0, catalogo);

        return null;
    }

    // Copia de la base original que se conserva al cifrarla
    private Path respaldoSinCifrar() {
        return Path.of(ruta + ".sin-cifrar.db");
    }

    // Copia el archivo antes de pasar al formato actual; quien llama debe confirmarlo con commit.
    // Devuelve la ruta de la copia
    public Path actualizarFormato() {

        Path copia = Path.of(ruta + switch (cifrado.firma()) {
            case Cifrado.FIRMA_V2 -> ".v2.db";
            case Cifrado.FIRMA_V3 -> ".v3.db";
            default -> ".v4.db";
        });

        try {
            byte[] contenido = new byte[Math.toIntExact(archivo.length())];
            archivo.seek(0);
            archivo.readFully(contenido);
            respaldar(copia, contenido);
        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo actualizar el formato: " + e.getMessage(), e);
        }

        modificarCifrado();

        return copia;
    }

    private static void respaldar(Path destino, byte[] contenido) throws IOException {

        // Puede existir ya si un intento anterior se interrumpió
        if (!Files.exists(destino)) {
            crearPrivado(destino);
            Files.write(destino, contenido, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
        } else if (!Arrays.equals(Files.readAllBytes(destino), contenido)) {
            throw new IOException("ya existe otro archivo " + destino);
        }
    }

    private void convertir() throws IOException {

        byte[] original = new byte[Math.toIntExact(archivo.length())];

        archivo.seek(0);
        archivo.readFully(original);

        respaldar(respaldoSinCifrar(), original);

        if (esPosix()) {
            Files.setPosixFilePermissions(ruta, SOLO_DUENO);
        }

        for (int id = 0; id < original.length / Page.SIZE; id++) {
            Page pagina = new Page(Arrays.copyOfRange(original, id * Page.SIZE, (id + 1) * Page.SIZE));
            principal.poner(id, pagina);
        }
    }

    // Además, termina lo que un cierre inesperado dejó confirmado pero sin aplicar
    public boolean desbloquear(String usuario, char[] password) {

        try {

            if (!pendientes.containsKey(0) && cifrado.firma() != Cifrado.FIRMA && cifrado.firma() != Cifrado.FIRMA_V4) {

                if (!pendientes.isEmpty()) {
                    throw new IllegalStateException(
                            "Quedó una transacción a medias: abre la base una vez con la versión anterior del programa"
                    );
                }

                // Los formatos anteriores no tienen sello
                if (!cifrado.desbloquear(usuario, password)) {
                    return false;
                }

                merkle = new Merkle(calcularHuellas(Map.of()));
                abierto();
                return true;
            }

            if (pendientes.containsKey(0)) {

                if (cifrado.desbloquear(usuario, password) && comprobarSello(cifrado, pendientes)) {
                    aplicar(pendientes);
                    descartarPendientes();
                    abierto();
                    return true;
                }

                if (!estaCifrado()) {
                    return false;
                }
            }

            Cifrado actual = new Cifrado();
            actual.cargar(leerBloque(0));

            if (!actual.desbloquear(usuario, password)) {
                return false;
            }

            if (pendientes.containsKey(0)) {

                cifrado.usarLlaveDe(actual);

                // El WAL es auténtico y trae otra contraseña: esta ya no sirve
                if (comprobarSello(cifrado, pendientes)) {
                    return false;
                }

                // El servidor pudo cambiar la clave maestra: solo él puede saber si el WAL es auténtico
                boolean delServidor = !usuario.equals(SERVIDOR)
                        && (cifrado.ranura(SERVIDOR) != null || actual.ranura(SERVIDOR) != null);

                if (delServidor || actual.firma() != Cifrado.FIRMA && actual.firma() != Cifrado.FIRMA_V4) {
                    throw new IllegalStateException(
                            "Quedó una transacción a medias: inicia el servidor para terminarla"
                    );
                }
            }

            if (!comprobarSello(actual, Map.of())) {
                throw new IllegalStateException(
                        "El archivo está dañado o fue alterado: hay partes que no son de la última transacción"
                );
            }

            cifrado = actual;
            descartarPendientes();
            abierto();

            return true;

        } catch (IOException e) {
            fallido = true;
            throw new UncheckedIOException("No se pudo leer el archivo: " + e.getMessage(), e);
        }
    }

    private void descartarPendientes() throws IOException {
        pendientes = Map.of();
        wal.vaciar();
    }

    // Comprueba cómo quedaría el archivo tras aplicar nuevos
    private boolean comprobarSello(Cifrado llave, Map<Integer, byte[]> nuevos) throws IOException {

        // Con un número de página imposible no se intenta siquiera
        if (nuevos.keySet().stream().anyMatch(id -> id > archivoBloques() + nuevos.size())) {
            return false;
        }

        if (nuevos.isEmpty() && llave.firma() == Cifrado.FIRMA) {

            List<byte[]> hojas = leerHojas();

            if (hojas != null) {

                Merkle guardado = Merkle.deHojas(hojas);

                if (llave.selloValido(List.of(guardado.raiz()))) {
                    porComprobar = hojas.toArray(new byte[0][]);
                    merkle = guardado;
                    return true;
                }
            }
        }

        List<byte[]> huellas = calcularHuellas(nuevos);
        Merkle calculado = new Merkle(huellas);

        if (!llave.selloValido(llave.firma() == Cifrado.FIRMA ? List.of(calculado.raiz()) : huellas)) {
            return false;
        }

        merkle = calculado;
        return true;
    }

    private Path rutaHojas() {
        return Path.of(ruta + "-huellas");
    }

    // null si no hay, o no son de este archivo. No hace falta fiarse de ellas: las comprueba el sello
    private List<byte[]> leerHojas() {

        try {

            long paginas = archivoBloques() - 1;

            if (!Files.exists(rutaHojas()) || Files.size(rutaHojas()) != paginas * HOJA) {
                return null;
            }

            byte[] bytes = Files.readAllBytes(rutaHojas());
            List<byte[]> hojas = new ArrayList<>();

            for (int i = 0; i < bytes.length; i += HOJA) {
                hojas.add(Arrays.copyOfRange(bytes, i, i + HOJA));
            }

            return hojas;

        } catch (IOException e) {
            return null;
        }
    }

    // Solo si todo está en el archivo. Si falla, al abrir se leerá la base entera
    private void guardarHojas() {

        if (fallido || !versiones.isEmpty() || cifradoArchivo == null || cifradoArchivo.firma() != Cifrado.FIRMA) {
            return;
        }

        List<byte[]> hojas = merkle.hojas();
        ByteBuffer bytes = ByteBuffer.allocate(hojas.size() * HOJA);
        hojas.forEach(bytes::put);

        try {
            if (!Files.exists(rutaHojas())) {
                crearPrivado(rutaHojas());
            }
            Files.write(rutaHojas(), bytes.array());
        } catch (IOException e) {
            // Solo sirve para abrir más rápido
        }
    }

    private byte[] leerComprobada(int pageId) throws IOException {

        byte[] bloque = leerBloque(pageId + 1);
        byte[] hoja = porComprobar != null && pageId < porComprobar.length ? porComprobar[pageId] : null;

        if (hoja != null && !Arrays.equals(hoja, Merkle.hoja(pageId, Cifrado.huella(bloque)))) {
            throw new IllegalStateException(
                    "El archivo está dañado o fue alterado: la página " + pageId + " no es la de la última transacción");
        }

        return bloque;
    }

    private long archivoBloques() {
        try {
            return archivo.length() / Cifrado.BLOQUE;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // La de cada página, en orden. Si falta alguna, el sello no coincidirá
    private List<byte[]> calcularHuellas(Map<Integer, byte[]> nuevos) throws IOException {

        List<byte[]> calculadas = new ArrayList<>();
        long bloques = Math.max(archivoBloques(), nuevos.keySet().stream().mapToInt(id -> id + 1).max().orElse(0));

        for (int id = 1; id < bloques; id++) {
            byte[] bloque = nuevos.get(id);
            calculadas.add(bloque == null && id >= archivoBloques() ? new byte[0]
                    : Cifrado.huella(bloque == null ? leerBloque(id) : bloque));
        }

        return calculadas;
    }

    private void abierto() throws IOException {

        cifradoArchivo = cifrado;

        // Los formatos sin sello tampoco tienen contador
        boolean conSello = cifrado.firma() == Cifrado.FIRMA || cifrado.firma() == Cifrado.FIRMA_V4;

        cifradoWal = cifrado;

        if (testigo != null && conSello) {
            testigo.comprobar(cifrado.contador(), cifrado.sello());
        }
    }

    // Guarda un secreto en un archivo que solo puede leer su dueño
    public static void guardarSecreto(Path destino, String secreto) throws IOException {
        Files.deleteIfExists(destino);
        crearPrivado(destino);
        Files.writeString(destino, secreto, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
    }

    // Las versiones que ya existen siguen usando el objeto anterior, con su clave
    private void modificarCifrado() {
        if (anterior == null) {

            // Lo que falta por escribir lleva el sello del anterior
            synchronized (disco) {
                vaciarCola();
            }

            anterior = cifrado;
            cifrado = cifrado.copia();
        }
    }

    // null si no tiene
    public Credencial ranura(String nombre) {
        return cifrado.ranura(nombre);
    }

    public void ponerRanura(String nombre, char[] password) {
        modificarCifrado();
        cifrado.ponerRanura(nombre, password);
    }

    public void quitarRanura(String nombre) {
        modificarCifrado();
        cifrado.quitarRanura(nombre);
    }

    // Vuelve a cifrar todo con otra clave maestra. Solo queda la ranura indicada
    public void cambiarLlave(String nombre, char[] password) {

        int paginas = pagina(0).getDatos().getInt(4);

        for (int id = 0; id < paginas; id++) {
            aliviar();
            modificable(id);
        }

        modificarCifrado();
        cifrado.nuevaLlave();
        cifrado.ponerRanura(nombre, password);
    }

    // Lo que ve quien escribe directamente, con sus propios cambios
    @Override
    public Page pagina(int pageId) {
        return principal.pagina(pageId);
    }

    @Override
    public Page modificable(int pageId) {
        return principal.modificable(pageId);
    }

    @Override
    public int nuevaPagina() {
        return principal.nuevaPagina();
    }

    @Override
    public void aliviar() {
        principal.aliviar();
    }

    @Override
    public void catalogoCambiado() {
        principal.catalogoCambiado();
    }

    public Escritura getPrincipal() {
        return principal;
    }

    // Se puede usar para una transacción tras otra
    public Escritura nuevaEscritura() {
        Escritura nueva = new Escritura();
        abiertas.add(nueva);
        return nueva;
    }

    private Path rutaTemporal() {
        return Path.of(ruta + "-tmp");
    }

    // Una página que no cabía en memoria. Con su resumen se nota si alguien cambia el archivo
    private record Fuera(long posicion, Cifrado cifrado, byte[] huella) {
    }

    // Los cambios sin confirmar de una transacción. Lee siempre lo último escrito: si otra cambia una de sus
    // páginas queda obsoleta, y hay que vaciarla y volver a hacer los cambios. Solo se usa con el turno
    public final class Escritura implements Paginas, AutoCloseable {

        // Page, o Fuera si no cabe en memoria
        private final TreeMap<Integer, Object> sucias = new TreeMap<>();
        private int enMemoria;

        // Lo que había al empezar la instrucción: byte[], Fuera, o null si la página no tenía cambios
        private Map<Integer, Object> marca;
        private int marcadas;

        // Páginas de Fuera que se acaban de leer
        private final Map<Integer, Page> releidas = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, Page> eldest) {
                return size() > 256;
            }
        };

        private boolean usaTemporal;
        private boolean cambioCatalogo;
        private boolean obsoleta;

        private Escritura() {
        }

        // true si la página puede no ser la misma que en la foto de ese commit
        public boolean cambioDesde(int pageId, long commit) {
            return sucias.containsKey(pageId) || ultimoCambio.getOrDefault(pageId, 0L) > commit;
        }

        // La página entera, aunque aún no exista
        public void reemplazar(int pageId, byte[] bytes) {
            poner(pageId, new Page(bytes));
        }

        public boolean tieneCambios() {
            return !sucias.isEmpty();
        }

        public boolean isObsoleta() {
            return obsoleta;
        }

        // nueva es una Page, un Fuera, o null si la página deja de tener cambios
        private void poner(int pageId, Object nueva) {

            Object vieja = nueva == null ? sucias.remove(pageId) : sucias.put(pageId, nueva);

            enMemoria += (nueva instanceof Page ? 1 : 0) - (vieja instanceof Page ? 1 : 0);
            releidas.remove(pageId);
        }

        @Override
        public Page pagina(int pageId) {

            Object sucia = sucias.get(pageId);

            if (sucia instanceof Fuera fuera) {
                return releidas.computeIfAbsent(pageId, id -> Page.soloLectura(leerTemporal(id, fuera)));
            }

            return sucia instanceof Page pagina ? Page.soloLectura(pagina.bytes()) : leerUltima(pageId);
        }

        @Override
        public Page modificable(int pageId) {

            Object sucia = sucias.get(pageId);

            if (marca != null && !marca.containsKey(pageId)) {
                marca.put(pageId, sucia instanceof Page pagina ? pagina.bytes().clone() : sucia);
                marcadas += sucia instanceof Page ? 1 : 0;
            }

            if (sucia instanceof Page pagina) {
                return pagina;
            }

            Page pagina = new Page(sucia instanceof Fuera fuera ? leerTemporal(pageId, fuera)
                    : leerUltima(pageId).bytes().clone());

            poner(pageId, pagina);

            return pagina;
        }

        // Reserva una página vacía y devuelve su id
        @Override
        public int nuevaPagina() {

            Page catalogo = modificable(0);
            int pageId = catalogo.getDatos().getInt(4);

            Page pagina = new Page(new byte[Page.SIZE]);
            pagina.inicializar();
            poner(pageId, pagina);

            if (marca != null) {
                marca.put(pageId, null);
            }

            catalogo.getDatos().putInt(4, pageId + 1);

            return pageId;
        }

        @Override
        public void catalogoCambiado() {
            cambioCatalogo = true;
        }

        @Override
        public void aliviar() {

            if (enMemoria > maxSucias) {
                sucias.replaceAll((id, sucia) -> sucia instanceof Page pagina ? sacar(id, pagina.bytes()) : sucia);
                enMemoria = 0;
            }

            if (marcadas > maxSucias) {
                marca.replaceAll((id, antes) -> antes instanceof byte[] bytes ? sacar(id, bytes) : antes);
                marcadas = 0;
            }
        }

        private Fuera sacar(int pageId, byte[] bytes) {

            try {

                if (temporal == null) {
                    temporal = abrirPrivado(rutaTemporal());
                }

                if (!usaTemporal) {
                    usaTemporal = true;
                    usosTemporal++;
                }

                byte[] bloque = cifrado.cifrarPagina(pageId, bytes);
                Fuera fuera = new Fuera(finTemporal, cifrado, Cifrado.huella(bloque));

                temporal.seek(finTemporal);
                temporal.write(bloque);
                finTemporal += bloque.length;

                return fuera;

            } catch (IOException e) {
                throw new UncheckedIOException("La transacción no cabe en memoria ni en el disco: " + e.getMessage(), e);
            }
        }

        private byte[] leerTemporal(int pageId, Fuera fuera) {

            byte[] bloque;

            try {
                bloque = Pager.leer(temporal.getChannel(), fuera.posicion(), Cifrado.BLOQUE);
            } catch (IOException e) {
                throw new UncheckedIOException("No se pudo leer el archivo temporal", e);
            }

            if (!Arrays.equals(Cifrado.huella(bloque), fuera.huella())) {
                throw new IllegalStateException("El archivo temporal está dañado o fue alterado");
            }

            return fuera.cifrado().descifrarPagina(pageId, bloque);
        }

        // Empieza una instrucción que se podrá deshacer sin perder el resto de la transacción
        public void marcar() {
            marca = new HashMap<>();
            marcadas = 0;
        }

        public void quitarMarca() {
            marca = null;
            marcadas = 0;
        }

        public void volverAMarca() {
            marca.forEach((pageId, antes) -> poner(pageId, antes instanceof byte[] bytes ? new Page(bytes) : antes));
            quitarMarca();
        }

        // Descarta los cambios
        public void vaciar() {

            quitarMarca();
            sucias.clear();
            releidas.clear();
            enMemoria = 0;
            cambioCatalogo = false;
            obsoleta = false;

            if (!usaTemporal) {
                return;
            }

            usaTemporal = false;
            usosTemporal--;

            if (usosTemporal == 0) {
                finTemporal = 0;
                try {
                    temporal.setLength(0);
                } catch (IOException e) {
                    // Solo ocupa disco: se borra al cerrar
                }
            }
        }

        @Override
        public void close() {
            vaciar();
            abiertas.remove(this);
        }

        private byte[] bytes(int pageId) {
            return sucias.get(pageId) instanceof Page pagina ? pagina.bytes() : leerTemporal(pageId, (Fuera) sucias.get(pageId));
        }
    }

    // Cifra cada página al escribirla, y al final el sello de todas
    private Iterator<Map.Entry<Integer, byte[]>> bloques(Iterator<Integer> paginas, IntFunction<byte[]> bytes) {
        return new Iterator<>() {

            private boolean sellado;

            @Override
            public boolean hasNext() {
                return !sellado;
            }

            @Override
            public Map.Entry<Integer, byte[]> next() {

                if (!paginas.hasNext()) {
                    sellado = true;
                    return Map.entry(0, cifradoWal.sellar(merkle.raiz()));
                }

                int pageId = paginas.next();
                byte[] bloque = cifradoWal.cifrarPagina(pageId, bytes.apply(pageId));

                merkle.poner(pageId, Cifrado.huella(bloque));

                return Map.entry(pageId + 1, bloque);
            }
        };
    }

    // Lo último que confirmó cualquier transacción. Solo con el turno
    private Page leerUltima(int pageId) {

        synchronized (cola) {

            Page pagina = porEscribir.getOrDefault(pageId, escribiendo.get(pageId));

            if (pagina != null && !fallido) {
                return pagina;
            }
        }

        return leer(pageId, Long.MAX_VALUE);
    }

    // La versión más reciente de la página hasta ese commit
    private Page leer(int pageId, long commit) {

        if (fallido) {
            throw new IllegalStateException(FALLIDO);
        }

        aplicacion.readLock().lock();

        try {

            Version version = versiones.get(pageId);

            while (version != null && version.commit() > commit) {
                version = version.anterior();
            }

            Clave clave = new Clave(pageId, version == null ? 0 : version.commit());
            Page pagina;

            Map<Clave, Page> actual = cache;

            synchronized (actual) {
                pagina = actual.get(clave);
            }

            if (pagina == null) {

                pagina = Page.soloLectura(version == null
                        ? cifradoArchivo.descifrarPagina(pageId, leerComprobada(pageId))
                        : version.cifrado().descifrarPagina(pageId, wal.leer(version.posicion())));

                guardarEnCache(clave, pagina);
            }

            return pagina;

        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo leer la página " + pageId, e);
        } finally {
            aplicacion.readLock().unlock();
        }
    }

    private void guardarEnCache(Clave clave, Page pagina) {
        Map<Clave, Page> actual = cache;
        synchronized (actual) {
            actual.put(clave, pagina);
        }
    }

    private static Map<Clave, Page> nuevaCache() {
        return new LinkedHashMap<>(1024, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Clave, Page> eldest) {
                return size() > maxCache;
            }
        };
    }

    // Los demás ya ven los cambios al escribir, pero no están en el disco hasta llamar a confirmar con el número que
    // devuelve, que ya no necesita el turno
    public long commit() {
        return commit(principal);
    }

    public long commit(Escritura escritura) {

        TreeMap<Integer, Object> sucias = escritura.sucias;

        if (sucias.isEmpty() && anterior == null) {
            return escrito.commit();
        }

        if (fallido) {
            throw new IllegalStateException(FALLIDO);
        }

        long commit = escrito.commit() + 1;
        Confirmado nuevo = new Confirmado(commit, escritura.cambioCatalogo ? commit : escrito.catalogo());

        // Antes de que otro hilo pueda confirmarla: una copia que ya la viera no debe perderse estas páginas
        sucias.keySet().forEach(pageId -> ultimoCambio.put(pageId, commit));

        if (anterior != null || escritura.usaTemporal) {

            // Otra clave, o páginas que no están en memoria
            synchronized (disco) {
                vaciarCola();
                cifradoWal = cifrado;
                aplicarYa |= anterior != null;
                escribirEnWal(sucias.navigableKeySet(), escritura::bytes, nuevo);
                escrito = nuevo;
            }

        } else {
            synchronized (cola) {
                sucias.forEach((pageId, sucia) -> porEscribir.put(pageId, Page.soloLectura(((Page) sucia).bytes())));
                escrito = nuevo;
            }
        }

        for (Escritura otra : abiertas) {
            otra.obsoleta |= otra != escritura && !Collections.disjoint(otra.sucias.keySet(), sucias.keySet());
        }

        boolean cambioCifrado = anterior != null;
        anterior = null;
        escritura.vaciar();

        if (cambioCifrado) {
            confirmar(commit);
        }

        return commit;
    }

    // Hay que tener disco
    private void vaciarCola() {

        Confirmado ultimo;
        TreeMap<Integer, Page> paginas;

        synchronized (cola) {

            if (porEscribir.isEmpty()) {
                return;
            }

            ultimo = escrito;
            paginas = porEscribir;
            escribiendo = paginas;
            porEscribir = new TreeMap<>();
        }

        escribirEnWal(paginas.navigableKeySet(), pageId -> paginas.get(pageId).bytes(), ultimo);
        paginas.forEach((pageId, pagina) -> guardarEnCache(new Clave(pageId, ultimo.commit()), pagina));

        synchronized (cola) {
            escribiendo = new TreeMap<>();
        }
    }

    // Como una sola transacción: tras un corte están todas las páginas o ninguna
    private void escribirEnWal(Set<Integer> paginas, IntFunction<byte[]> bytes, Confirmado ultimo) {

        if (fallido) {
            throw new IllegalStateException(FALLIDO);
        }

        try {

            wal.agregar(paginas.size() + 1, bloques(paginas.iterator(), bytes)).forEach((id, posicion) -> {
                if (id > 0) {
                    versiones.merge(id - 1, new Version(ultimo.commit(), posicion, cifradoWal, null),
                            (vieja, nueva) -> new Version(nueva.commit(), nueva.posicion(), nueva.cifrado(), vieja));
                }
            });

        } catch (IOException | RuntimeException e) {
            fallido = true;
            throw new IllegalStateException("No se pudo escribir en disco: " + e.getMessage(), e);
        }

        enWal = ultimo;
    }

    // Cambia solo cuando cambia el catálogo
    public long versionCatalogo() {
        return escrito.catalogo();
    }

    // El número de la última transacción, aunque aún no esté en el disco
    public long ultimoCommit() {
        return escrito.commit();
    }

    public long ultimoDurable() {
        return durable.commit();
    }

    // Espera a que la transacción sobreviva a un corte de luz. Una sola escritura sirve a todas las que esperan
    public void confirmar(long commit) {

        if (durable.commit() >= commit) {
            return;
        }

        synchronized (disco) {
            vaciarCola();
        }

        synchronized (sincronia) {

            if (durable.commit() >= commit) {
                return;
            }

            if (sincronizar()) {
                synchronized (disco) {

                    // Otros pudieron escribir en el WAL mientras tanto
                    if (enWal != durable) {
                        sincronizar();
                    }

                    aplicarWal();
                }
            }
        }
    }

    // Devuelve true si toca pasar el WAL al archivo. Hay que tener sincronia
    private boolean sincronizar() {

        Confirmado ultimo;
        long contador;
        byte[] sello;
        boolean aplicar;

        synchronized (disco) {

            if (fallido) {
                throw new IllegalStateException(FALLIDO);
            }

            ultimo = enWal;
            contador = cifradoWal.contador();
            sello = cifradoWal.sello();
            aplicar = aplicarYa || wal.tamano() > siguienteAplicacion;
        }

        try {

            wal.sincronizar();

            if (testigo != null) {
                testigo.guardar(contador, sello);
            }

        } catch (IOException e) {
            fallido = true;
            throw new UncheckedIOException("No se pudo escribir en disco: " + e.getMessage(), e);
        }

        durable = ultimo;

        return aplicar;
    }

    // Con lecturas constantes nunca habría un momento libre: las nuevas ya ven lo último, así que basta
    // con que terminen las que empezaron antes. Una muy larga no debe detener las escrituras
    private boolean esperarLectores() {

        long limite = System.nanoTime() + 200_000_000;

        synchronized (instantaneas) {

            while (!instantaneas.isEmpty() && instantaneas.firstKey() < durable.commit()) {

                long falta = (limite - System.nanoTime()) / 1_000_000;

                if (falta <= 0) {
                    return false;
                }

                try {
                    instantaneas.wait(falta);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }

        return true;
    }

    // Pasa el WAL al archivo, si nadie está leyendo una versión anterior. Hay que tener sincronia y disco, y haber
    // sincronizado el WAL
    private void aplicarWal() {

        if (!esperarLectores()) {
            aplicarYa = false;
            siguienteAplicacion = wal.tamano() + MAX_WAL / 4;
            return;
        }

        // Las instantáneas que se abran desde aquí son de este mismo commit: leen lo mismo en los dos sitios
        try {

            FileChannel canal = archivo.getChannel();

            for (Map.Entry<Integer, Version> pagina : new TreeMap<>(versiones).entrySet()) {
                escribirBloque(canal, pagina.getKey() + 1, wal.leer(pagina.getValue().posicion()));
            }

            escribirBloque(canal, 0, cifradoWal.encabezado());
            canal.force(true);

            aplicacion.writeLock().lock();

            try {

                Map<Clave, Page> actual = cache;

                synchronized (actual) {
                    versiones.forEach((pageId, version) -> {

                        Page pagina = actual.remove(new Clave(pageId, version.commit()));

                        actual.remove(new Clave(pageId, 0));

                        if (pagina != null) {
                            actual.put(new Clave(pageId, 0), pagina);
                        }
                    });
                }

                if (porComprobar != null) {
                    versiones.keySet().stream().filter(id -> id < porComprobar.length).forEach(id -> porComprobar[id] = null);
                }

                versiones.clear();
                cifradoArchivo = cifradoWal;
                wal.vaciar();

            } finally {
                aplicacion.writeLock().unlock();
            }

        } catch (IOException e) {
            fallido = true;
            throw new UncheckedIOException("No se pudo escribir en disco: " + e.getMessage(), e);
        }

        aplicarYa = false;
        siguienteAplicacion = MAX_WAL;
    }

    private static void escribirBloque(FileChannel canal, int id, byte[] bloque) throws IOException {

        ByteBuffer salida = ByteBuffer.wrap(bloque);

        while (salida.hasRemaining()) {
            canal.write(salida, (long) id * Cifrado.BLOQUE + salida.position());
        }
    }

    // Lo confirmado en este momento, aunque después cambie. Hay que cerrarla
    public final class Instantanea implements Paginas, AutoCloseable {

        private final Confirmado confirmado;
        private boolean cerrada;

        private Instantanea() {
            synchronized (instantaneas) {
                confirmado = durable;
                instantaneas.merge(confirmado.commit(), 1, Integer::sum);
            }
        }

        @Override
        public Page pagina(int pageId) {
            return leer(pageId, confirmado.commit());
        }

        public long commit() {
            return confirmado.commit();
        }

        // Para las copias de la base en otros servidores
        public byte[] bytes(int pageId) {
            return pagina(pageId).bytes();
        }

        private int paginas() {
            return pagina(0).getDatos().getInt(4);
        }

        // El resumen de cada página, uno tras otro
        public byte[] huellas() {

            ByteBuffer huellas = ByteBuffer.allocate(Math.multiplyExact(paginas(), HUELLA));

            for (int id = 0; huellas.hasRemaining(); id++) {
                huellas.put(resumen(id));
            }

            return huellas.array();
        }

        // Las que no son iguales que las de otra base
        public List<Integer> distintas(byte[] huellas) {
            return IntStream.range(0, paginas()).filter(id -> (id + 1) * HUELLA > huellas.length
                    || !Arrays.equals(resumen(id), Arrays.copyOfRange(huellas, id * HUELLA, (id + 1) * HUELLA))).boxed().toList();
        }

        // Puede incluir alguna que cambió después
        public List<Integer> cambiadas(long desde) {
            int paginas = paginas();
            return ultimoCambio.entrySet().stream().filter(cambio -> cambio.getValue() > desde && cambio.getKey() < paginas)
                    .map(Map.Entry::getKey).sorted().toList();
        }

        private byte[] resumen(int pageId) {
            try {
                return MessageDigest.getInstance("SHA-256").digest(bytes(pageId));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        // Cambia solo cuando cambia el catálogo
        public long versionCatalogo() {
            return confirmado.catalogo();
        }

        @Override
        public void close() {

            if (cerrada) {
                return;
            }

            cerrada = true;

            synchronized (instantaneas) {
                instantaneas.computeIfPresent(confirmado.commit(), (c, n) -> n == 1 ? null : n - 1);
                instantaneas.notifyAll();
            }
        }
    }

    public Instantanea instantanea() {
        return new Instantanea();
    }

    // Tras agotar la pila no se puede confiar en lo que quedó en memoria
    public void vaciarCache() {
        cache = nuevaCache();
    }

    // Vuelve a lo último confirmado
    public void rollback() {

        principal.vaciar();
        deshacerCifrado();
    }

    public void deshacerCifrado() {
        if (anterior != null) {
            cifrado = anterior;
            anterior = null;
        }
    }

    public boolean isFallido() {
        return fallido;
    }

    private void aplicar(Map<Integer, byte[]> bloques) throws IOException {

        for (Map.Entry<Integer, byte[]> bloque : bloques.entrySet()) {
            archivo.seek((long) bloque.getKey() * bloque.getValue().length);
            archivo.write(bloque.getValue());
        }

        archivo.getChannel().force(true);
    }

    // Lo que no pasó por commit() se pierde. Si no se puede aplicar el WAL, se hará al volver a abrir
    @Override
    public void close() {

        try {
            if (!fallido && archivo.getChannel().isOpen()) {

                principal.vaciar();
                confirmar(escrito.commit());

                synchronized (sincronia) {
                    synchronized (disco) {
                        if (!versiones.isEmpty()) {
                            aplicarWal();
                        }
                    }
                }
            }

            if (archivo.getChannel().isOpen()) {
                guardarHojas();
            }
        } finally {
            cerrar();
        }
    }

    private void cerrar() {

        try {
            cerrarArchivos();
        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo cerrar el archivo", e);
        }
    }

    // El WAL se cierra primero, mientras el bloqueo del archivo sigue activo
    private void cerrarArchivos() throws IOException {
        try (archivo; Wal w = wal; Testigo t = testigo; RandomAccessFile tmp = temporal) {
        }
        Files.deleteIfExists(rutaTemporal());
    }
}
