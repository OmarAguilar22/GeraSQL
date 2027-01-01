package com.gerasql;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;

// Conexiones por red. El certificado lo firma el propio servidor: el cliente lo reconoce por su huella, como en SSH.
// Dentro va otra capa, ClaveDeRed, porque el intercambio de claves de Java 21 no resiste ordenadores cuánticos
class Tls {

    // No protege nada: lo que importa son los permisos del archivo
    private static final String PASSWORD = "gerasql";
    private static final String ALIAS = "servidor";

    private static final String[] PROTOCOLOS = {"TLSv1.3"};

    // La huella recibida no es la esperada, o no se esperaba ninguna
    static class HuellaDesconocida extends IOException {

        final String huella;

        HuellaDesconocida(String huella) {
            super("La huella del servidor es " + huella);
            this.huella = huella;
        }
    }

    // keytool viene con Java
    static void crearCertificado(Path destino) throws IOException {

        // keytool no deja elegir los permisos: se crea en una carpeta en la que solo entra su dueño
        Path carpeta = Files.createTempDirectory(destino.toAbsolutePath().getParent(), "certificado");
        Path nuevo = carpeta.resolve("p12");

        try {
            generar(nuevo);
            Files.move(nuevo, destino);
        } finally {
            Files.deleteIfExists(nuevo);
            Files.delete(carpeta);
        }
    }

    private static void generar(Path destino) throws IOException {

        Process keytool = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", ALIAS, "-keyalg", "RSA", "-keysize", "3072", "-validity", "3650",
                "-dname", "CN=GeraSQL", "-storetype", "PKCS12", "-keystore", destino.toString(), "-storepass", PASSWORD
        ).redirectErrorStream(true).start();

        String salida = new String(keytool.getInputStream().readAllBytes());

        try {
            if (keytool.waitFor() != 0) {
                throw new IOException("No se pudo crear el certificado: " + salida);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }

        if (Files.getFileStore(destino).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(destino, PosixFilePermissions.fromString("rw-------"));
        }
    }

    private static KeyStore leer(Path certificado) throws IOException, GeneralSecurityException {

        KeyStore almacen = KeyStore.getInstance("PKCS12");

        try (InputStream entrada = Files.newInputStream(certificado)) {
            almacen.load(entrada, PASSWORD.toCharArray());
        }

        return almacen;
    }

    static String huella(Path certificado) throws IOException {
        try {
            return huella(leer(certificado).getCertificate(ALIAS));
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    private static String huella(Certificate certificado) throws CertificateException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificado.getEncoded()));
        } catch (GeneralSecurityException e) {
            throw new CertificateException(e);
        }
    }

    static SSLSocketFactory delServidor(Path certificado) throws IOException {
        try {

            KeyManagerFactory claves = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            claves.init(leer(certificado), PASSWORD.toCharArray());

            SSLContext contexto = SSLContext.getInstance("TLS");
            contexto.init(claves.getKeyManagers(), null, null);

            return contexto.getSocketFactory();

        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    // Cierra la conexión de red directamente: cerrar la de TLS puede bloquearse si el otro lado no lee
    static Canal aceptar(SSLSocketFactory fabrica, Socket socket, String clave) throws IOException {
        Socket seguro = cifrar(fabrica, socket);
        return ClaveDeRed.canal(socket, seguro.getInputStream(), seguro.getOutputStream(), clave, true);
    }

    static Socket cifrar(SSLSocketFactory fabrica, Socket socket) throws IOException {

        // Sin esto, una respuesta en varios trozos espera unos 40 ms a que el cliente confirme el primero
        socket.setTcpNoDelay(true);

        SSLSocket seguro = (SSLSocket) fabrica.createSocket(socket, null, true);
        seguro.setEnabledProtocols(PROTOCOLOS);

        return seguro;
    }

    // La de un servidor que aún no se conoce
    static String leerHuella(InetSocketAddress direccion) throws IOException {
        try (SSLSocket socket = conectar(direccion, null)) {
            throw new IllegalStateException();
        } catch (HuellaDesconocida e) {
            return e.huella;
        }
    }

    // huella es null si aún no se conoce el servidor: siempre falla, y la excepción la trae
    static SSLSocket conectar(InetSocketAddress direccion, String huella) throws IOException {

        String[] recibida = new String[1];

        X509TrustManager confianza = new X509TrustManager() {

            @Override
            public void checkClientTrusted(X509Certificate[] cadena, String tipo) throws CertificateException {
                throw new CertificateException();
            }

            @Override
            public void checkServerTrusted(X509Certificate[] cadena, String tipo) throws CertificateException {

                recibida[0] = huella(cadena[0]);

                if (!recibida[0].equals(huella)) {
                    throw new CertificateException("Huella desconocida");
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };

        SSLSocket socket = null;

        try {

            SSLContext contexto = SSLContext.getInstance("TLS");
            contexto.init(null, new TrustManager[]{confianza}, null);

            socket = (SSLSocket) contexto.getSocketFactory().createSocket();
            socket.setEnabledProtocols(PROTOCOLOS);
            socket.connect(direccion, 10_000);
            socket.startHandshake();

            return socket;

        } catch (IOException | GeneralSecurityException e) {

            if (socket != null) {
                socket.close();
            }

            if (recibida[0] != null && !recibida[0].equals(huella)) {
                throw new HuellaDesconocida(recibida[0]);
            }

            throw e instanceof IOException io ? io : new IOException(e);
        }
    }
}
