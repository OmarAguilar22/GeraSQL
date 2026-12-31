package com.gerasql.interprete;

import com.gerasql.storage.Blob;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

// Cifrado de valores: se cifra con la clave pública y solo la privada, que la base no guarda, lo descifra.
// Cada valor usa un par X25519 nuevo, del que sale su clave AES-256-GCM.
// Resultado: [ versión (1) | clave pública de ese par (44) | cifrado y comprobación ]
// shortcut: X25519 no resiste ordenadores cuánticos, añadir ML-KEM en otra versión al pasar a Java 24
final class CurvaEliptica {

    private static final String CURVA = "X25519";
    private static final int PUBLICA = 44;

    private CurvaEliptica() {
    }

    static String generarPar() {
        KeyPair par = nuevoPar();
        return "{\"publica\":\"" + Base64.getEncoder().encodeToString(par.getPublic().getEncoded())
                + "\",\"privada\":\"" + Base64.getEncoder().encodeToString(par.getPrivate().getEncoded()) + "\"}";
    }

    static Blob cifrar(String texto, String publica) {

        PublicKey destino;

        try {
            destino = leerPublica(Base64.getDecoder().decode(publica.strip()));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("La clave pública no es válida: usa la de GEN_KEY_PAIR()");
        }

        try {

            KeyPair par = nuevoPar();
            byte[] suya = par.getPublic().getEncoded();
            byte[] cifrado = aes(Cipher.ENCRYPT_MODE, par.getPrivate(), destino, suya)
                    .doFinal(texto.getBytes(StandardCharsets.UTF_8));

            return new Blob(ByteBuffer.allocate(1 + PUBLICA + cifrado.length)
                    .put((byte) 1).put(suya).put(cifrado).array());

        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("La clave pública no es válida: usa la de GEN_KEY_PAIR()");
        }
    }

    static String descifrar(Blob blob, String privada) {

        // Sin la causa ni la clave: el mensaje llega al cliente
        try {

            ByteBuffer entrada = ByteBuffer.wrap(blob.getBytes());

            if (entrada.remaining() > 1 + PUBLICA && entrada.get() == 1) {

                byte[] suya = new byte[PUBLICA];
                entrada.get(suya);
                byte[] cifrado = new byte[entrada.remaining()];
                entrada.get(cifrado);

                PrivateKey clave = KeyFactory.getInstance(CURVA)
                        .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privada.strip())));

                return new String(aes(Cipher.DECRYPT_MODE, clave, leerPublica(suya), suya).doFinal(cifrado),
                        StandardCharsets.UTF_8);
            }

        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // El mismo mensaje que si no es un valor cifrado
        }

        throw new IllegalArgumentException("No se pudo descifrar: la clave privada no es la suya o el dato cambió");
    }

    private static KeyPair nuevoPar() {
        try {
            return KeyPairGenerator.getInstance(CURVA).generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static PublicKey leerPublica(byte[] bytes) throws GeneralSecurityException {
        return KeyFactory.getInstance(CURVA).generatePublic(new X509EncodedKeySpec(bytes));
    }

    // El nonce puede ser fijo porque cada clave cifra un solo valor
    private static Cipher aes(int modo, PrivateKey mia, PublicKey suya, byte[] deEsteValor)
            throws GeneralSecurityException {

        KeyAgreement acuerdo = KeyAgreement.getInstance(CURVA);
        acuerdo.init(mia);
        acuerdo.doPhase(suya, true);

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(acuerdo.generateSecret(), "HmacSHA256"));
        mac.update("GeraSQL ENCRYPT 1".getBytes(StandardCharsets.US_ASCII));

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(modo, new SecretKeySpec(mac.doFinal(deEsteValor), "AES"), new GCMParameterSpec(128, new byte[12]));

        return cipher;
    }
}
