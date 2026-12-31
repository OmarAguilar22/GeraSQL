package com.gerasql.storage;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

// Una clave maestra aleatoria cifra las páginas con AES-256-GCM. Cada administrador, y el servidor,
// tienen en el encabezado una ranura con esa clave cifrada con su contraseña. Los demás usuarios no:
// su contraseña no sirve para descifrar el archivo.
// Solo criptografía simétrica: las curvas elípticas no resisten el algoritmo de Shor
class Cifrado {

    static final int FIRMA = 0x47535135; // "GSQ5"

    // El sello se calculaba recorriendo todas las huellas
    static final int FIRMA_V4 = 0x47535134; // "GSQ4"

    // Sin sello, y con una ranura para cada usuario
    static final int FIRMA_V3 = 0x47535133; // "GSQ3"
    static final int FIRMA_V2 = 0x47535132; // "GSQ2"

    static final int NONCE = 12;
    static final int TAG = 16;

    // Lo que ocupa en disco una página cifrada
    static final int BLOQUE = NONCE + Page.SIZE + TAG;

    // El encabezado termina con el número de la última transacción y el sello
    private static final int SELLO = 32;
    private static final int CONTADOR = BLOQUE - SELLO - 8;

    private static final SecureRandom AZAR = new SecureRandom();

    private final Map<String, Credencial> ranuras = new TreeMap<>();
    private SecretKey llave;

    private byte[] encabezado = new byte[BLOQUE];

    static boolean esFirma(int firma) {
        return firma == FIRMA || firma == FIRMA_V4 || firma == FIRMA_V3 || firma == FIRMA_V2;
    }

    Cifrado copia() {

        Cifrado copia = new Cifrado();

        copia.ranuras.putAll(ranuras);
        copia.llave = llave;
        copia.encabezado = encabezado;

        return copia;
    }

    // =====================================
    // RANURAS
    // =====================================

    boolean sinRanuras() {
        return ranuras.isEmpty();
    }

    Credencial ranura(String nombre) {
        return ranuras.get(nombre);
    }

    void ponerRanura(String nombre, char[] password) {

        Credencial anterior = ranuras.put(nombre, Credencial.crear(nombre, password, llave.getEncoded()));

        if (tamano() > CONTADOR) {
            if (anterior == null) {
                ranuras.remove(nombre);
            }
            throw new IllegalArgumentException("No caben más administradores");
        }
    }

    void quitarRanura(String nombre) {
        ranuras.remove(nombre);
    }

    // Las ranuras anteriores tienen la clave vieja: ya no sirven
    void nuevaLlave() {
        llave = new SecretKeySpec(aleatorio(32), "AES");
        ranuras.clear();
    }

    void usarLlaveDe(Cifrado otro) {
        llave = otro.llave;
    }

    // Devuelve false si no hay esa ranura o la contraseña no es correcta
    boolean desbloquear(String nombre, char[] password) {

        Credencial ranura = ranuras.get(nombre);
        byte[] secreto = ranura == null ? null : ranura.abrir(nombre, password);

        if (secreto == null) {
            return false;
        }

        llave = new SecretKeySpec(secreto, "AES");
        return true;
    }

    // =====================================
    // ENCABEZADO: hace falta sin cifrar para poder iniciar sesión
    // =====================================

    int firma() {
        return ByteBuffer.wrap(encabezado).getInt(0);
    }

    long contador() {
        return contador(encabezado);
    }

    static long contador(byte[] encabezado) {
        return ByteBuffer.wrap(encabezado).getLong(CONTADOR);
    }

    byte[] encabezado() {
        return encabezado;
    }

    private boolean tieneSello() {
        return firma() == FIRMA || firma() == FIRMA_V4;
    }

    byte[] sello() {
        return Arrays.copyOfRange(encabezado, BLOQUE - SELLO, BLOQUE);
    }

    void cargar(byte[] bloque) {

        encabezado = bloque;
        ranuras.clear();

        ByteBuffer entrada = ByteBuffer.wrap(bloque).position(4);

        try {

            for (int n = entrada.getInt(); n > 0; n--) {

                int longitud = entrada.getInt();

                if (longitud < 0 || longitud > entrada.remaining()) {
                    throw new BufferUnderflowException();
                }

                byte[] nombre = new byte[longitud];
                byte[] ranura = new byte[Credencial.BYTES];

                entrada.get(nombre).get(ranura);
                ranuras.put(new String(nombre, StandardCharsets.UTF_8), Credencial.leer(ranura));
            }

        } catch (BufferUnderflowException e) {
            throw new IllegalStateException("El encabezado del archivo está dañado o fue alterado");
        }
    }

    // Encabezado de la siguiente transacción. raiz resume el contenido de todas las páginas:
    // así no se puede sustituir ninguna por una versión anterior, aunque también sea auténtica
    byte[] sellar(byte[] raiz) {

        ByteBuffer salida = ByteBuffer.allocate(BLOQUE);

        salida.putInt(FIRMA).putInt(ranuras.size());

        ranuras.forEach((nombre, ranura) -> {
            byte[] bytes = nombre.getBytes(StandardCharsets.UTF_8);
            salida.putInt(bytes.length).put(bytes).put(ranura.bytes());
        });

        salida.putLong(CONTADOR, tieneSello() ? contador() + 1 : 1);
        salida.put(BLOQUE - SELLO, calcularSello(salida.array(), List.of(raiz)));
        encabezado = salida.array();

        return encabezado;
    }

    // resumen: la raíz, o todas las huellas en la versión 4
    boolean selloValido(Collection<byte[]> resumen) {
        return tieneSello() && MessageDigest.isEqual(sello(), calcularSello(encabezado, resumen));
    }

    private byte[] calcularSello(byte[] bloque, Collection<byte[]> huellas) {

        try {

            Mac mac = Mac.getInstance("HmacSHA256");

            // Una clave derivada: la maestra solo se usa para AES
            mac.init(new SecretKeySpec(llave.getEncoded(), "HmacSHA256"));
            byte[] derivada = mac.doFinal("sello".getBytes(StandardCharsets.UTF_8));

            mac.init(new SecretKeySpec(derivada, "HmacSHA256"));
            mac.update(bloque, 0, BLOQUE - SELLO);
            huellas.forEach(mac::update);

            return mac.doFinal();

        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // El nonce y el tag de GCM
    static byte[] huella(byte[] bloque) {
        return ByteBuffer.allocate(NONCE + TAG)
                .put(bloque, 0, NONCE).put(bloque, BLOQUE - TAG, TAG).array();
    }

    private int tamano() {

        int total = 8;

        for (String nombre : ranuras.keySet()) {
            total += 4 + nombre.getBytes(StandardCharsets.UTF_8).length + Credencial.BYTES;
        }

        return total;
    }

    // =====================================
    // PÁGINAS
    // =====================================

    // El id autenticado impide intercambiar páginas dentro del archivo
    byte[] cifrarPagina(int pageId, byte[] pagina) {
        return cifrar(llave, ByteBuffer.allocate(4).putInt(pageId).array(), pagina);
    }

    byte[] descifrarPagina(int pageId, byte[] bloque) {

        byte[] pagina = descifrar(llave, ByteBuffer.allocate(4).putInt(pageId).array(), bloque);

        if (pagina == null) {
            throw new IllegalStateException("La página " + pageId + " está dañada o fue alterada");
        }

        return pagina;
    }

    // Resultado: nonce + datos cifrados + tag
    static byte[] cifrar(SecretKey llave, byte[] contexto, byte[] datos) {

        byte[] nonce = aleatorio(NONCE);

        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, llave, new GCMParameterSpec(TAG * 8, nonce));
            cipher.updateAAD(contexto);
            return ByteBuffer.allocate(NONCE + datos.length + TAG).put(nonce).put(cipher.doFinal(datos)).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // Devuelve null si la clave no es la correcta o los datos cambiaron
    static byte[] descifrar(SecretKey llave, byte[] contexto, byte[] bytes) {

        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, llave, new GCMParameterSpec(TAG * 8, bytes, 0, NONCE));
            cipher.updateAAD(contexto);
            return cipher.doFinal(bytes, NONCE, bytes.length - NONCE);
        } catch (AEADBadTagException e) {
            return null;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] aleatorio(int bytes) {
        byte[] resultado = new byte[bytes];
        AZAR.nextBytes(resultado);
        return resultado;
    }
}
