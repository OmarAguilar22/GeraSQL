package com.gerasql;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

// Segunda capa de cifrado dentro de TLS, con una clave secreta que se copia una vez a cada equipo.
// TLS acuerda sus claves con curvas elípticas, que un ordenador cuántico podrá romper; AES-256 con una
// clave que nunca viaja por la red, no. Quien no la tenga ni siquiera llega a probar contraseñas
class ClaveDeRed {

    private static final int AZAR = 32;
    private static final int TAG = 16;
    private static final int MAX_TROZO = 16_384;

    private final SecretKeySpec clave;
    private final boolean servidor;
    private final DataInputStream entrada;
    private final DataOutputStream salida;

    // null hasta que los dos lados intercambian su número al azar
    private Sentido recepcion;
    private Sentido envio;

    private ClaveDeRed(String clave, boolean servidor, InputStream entrada, OutputStream salida) {
        this.clave = new SecretKeySpec(leer(clave), "HmacSHA256");
        this.servidor = servidor;
        this.entrada = new DataInputStream(new BufferedInputStream(entrada));
        this.salida = new DataOutputStream(new BufferedOutputStream(salida));
    }

    static String generar() {
        byte[] azar = new byte[32];
        new SecureRandom().nextBytes(azar);
        return Base64.getEncoder().encodeToString(azar);
    }

    private static byte[] leer(String clave) {

        try {

            byte[] bytes = Base64.getDecoder().decode(clave.strip());

            if (bytes.length == 32) {
                return bytes;
            }

        } catch (IllegalArgumentException e) {
            // El mismo mensaje que si mide otra cosa
        }

        throw new IllegalArgumentException("La clave de red no es válida: son 44 caracteres");
    }

    static Canal canal(Closeable socket, InputStream entrada, OutputStream salida, String clave, boolean servidor) {
        ClaveDeRed capa = new ClaveDeRed(clave, servidor, entrada, salida);
        return new Canal(socket, capa.new Recepcion(), capa.new Envio());
    }

    // Cifra en una dirección. El número de trozo impide repetirlos, quitarlos o cambiarlos de orden
    private static class Sentido {

        private final SecretKeySpec llave;
        private long trozo;

        Sentido(byte[] llave) {
            this.llave = new SecretKeySpec(llave, "AES");
        }

        byte[] aplicar(int modo, byte[] datos, int inicio, int cantidad) throws GeneralSecurityException {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] nonce = ByteBuffer.allocate(12).putInt(0).putLong(trozo++).array();
            cipher.init(modo, llave, new GCMParameterSpec(TAG * 8, nonce));
            return cipher.doFinal(datos, inicio, cantidad);
        }
    }

    // La primera vez que se envía o se recibe, no al conectar: así no detiene a quien acepta las conexiones
    private synchronized void iniciar() throws IOException {

        if (envio != null) {
            return;
        }

        byte[] mio = new byte[AZAR];
        byte[] suyo = new byte[AZAR];

        new SecureRandom().nextBytes(mio);
        salida.write(mio);
        salida.flush();
        entrada.readFully(suyo);

        byte[] azar = ByteBuffer.allocate(2 * AZAR).put(servidor ? suyo : mio).put(servidor ? mio : suyo).array();
        Sentido delCliente = new Sentido(derivar("cliente", azar));
        Sentido delServidor = new Sentido(derivar("servidor", azar));

        recepcion = servidor ? delCliente : delServidor;
        envio = servidor ? delServidor : delCliente;
    }

    private byte[] derivar(String sentido, byte[] azar) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(clave);
            mac.update(sentido.getBytes(StandardCharsets.US_ASCII));
            return mac.doFinal(azar);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private class Envio extends OutputStream {

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] datos, int inicio, int cantidad) throws IOException {

            iniciar();

            try {
                for (int i = 0; i < cantidad; i += MAX_TROZO) {
                    byte[] cifrado = envio.aplicar(
                            Cipher.ENCRYPT_MODE, datos, inicio + i, Math.min(MAX_TROZO, cantidad - i));
                    salida.writeInt(cifrado.length);
                    salida.write(cifrado);
                }
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
        }

        @Override
        public void flush() throws IOException {
            salida.flush();
        }
    }

    private class Recepcion extends InputStream {

        private byte[] trozo = new byte[0];
        private int i;

        @Override
        public int read() throws IOException {
            byte[] uno = new byte[1];
            return read(uno, 0, 1) == -1 ? -1 : uno[0] & 0xFF;
        }

        @Override
        public int read(byte[] destino, int inicio, int cantidad) throws IOException {

            if (cantidad == 0) {
                return 0;
            }

            iniciar();

            if (i == trozo.length && !cargar()) {
                return -1;
            }

            int leidos = Math.min(cantidad, trozo.length - i);

            System.arraycopy(trozo, i, destino, inicio, leidos);
            i += leidos;

            return leidos;
        }

        // Devuelve false si el otro lado cerró
        private boolean cargar() throws IOException {

            int longitud;

            try {
                longitud = entrada.readInt();
            } catch (EOFException e) {
                return false;
            }

            if (longitud <= TAG || longitud > MAX_TROZO + TAG) {
                throw new IOException("Clave de red incorrecta");
            }

            byte[] cifrado = new byte[longitud];

            entrada.readFully(cifrado);

            try {
                trozo = recepcion.aplicar(Cipher.DECRYPT_MODE, cifrado, 0, longitud);
                i = 0;
                return true;
            } catch (GeneralSecurityException e) {
                throw new IOException("Clave de red incorrecta", e);
            }
        }
    }
}
