package com.gerasql;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

// Las pruebas de un conector contra un servidor de verdad. Los argumentos son el comando que las ejecuta:
// java -cp ... com.gerasql.ConectorCheck node ../gerasql-node/prueba.mjs
public class ConectorCheck {

    public static void main(String[] args) throws Exception {

        if (args.length == 0) {
            throw new IllegalArgumentException("Falta el comando que prueba el conector");
        }

        Path carpeta = Files.createTempDirectory("gsql");
        Path certificado = carpeta.resolve("p12");
        String clave = ClaveDeRed.generar();

        Tls.crearCertificado(certificado);

        try (Servidor servidor = new Servidor(
                SqlCheck.abrir(carpeta.resolve("b.db")), carpeta.resolve("s"), Duration.ofSeconds(10), Duration.ofSeconds(5))) {

            int puerto = servidor.escucharRed(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), certificado, clave);

            ProcessBuilder prueba = new ProcessBuilder(args).inheritIO();
            prueba.environment().put("PUERTO", String.valueOf(puerto));
            prueba.environment().put("HUELLA", Tls.huella(certificado));
            prueba.environment().put("CLAVE_DE_RED", clave);
            prueba.environment().put("CLAVE", "secreto-admin");

            if (prueba.start().waitFor() != 0) {
                throw new AssertionError("Falló el conector");
            }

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
}
