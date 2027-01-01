package com.gerasql;

import com.gerasql.lexer.app.Lexer;
import com.gerasql.parser.app.Parser;
import com.gerasql.storage.Pager;

import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Properties;
import java.util.Scanner;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Main {

    // Los hace el cliente: el archivo está en su equipo, no en el del servidor
    private static final Pattern RESPALDO = Pattern.compile(
            "(EXPORT\\s+DATABASE\\s+TO|IMPORT\\s+DATABASE\\s+FROM)\\s+'([^']+)'\\s*;?", Pattern.CASE_INSENSITIVE
    );

    public static void main(String[] args) {

        // La consola de Windows no suele usar UTF-8; sin esto se corrompen los acentos
        Console consola = System.console();
        Charset charset = consola != null ? consola.charset() : Charset.defaultCharset();

        Scanner scanner = new Scanner(System.in, charset);

        try {

            switch (args.length == 0 ? "" : args[0]) {
                case "" -> {
                    mostrarLogo(consola);
                    abrirArchivo(consola, scanner, false);
                }
                // Para los instaladores
                case "--logo" -> mostrarLogo(consola);
                case "--jobs" -> abrirArchivo(consola, scanner, true);
                case "--conectar" -> conectar(consola, scanner, Destino.leer(args, 1));
                case "-h", "-p", "-U", "-c" -> conectar(consola, scanner, Destino.leer(args, 0));
                case "--preparar" -> preparar(consola, scanner, ruta(args, 1), ruta(args, 2),
                        args.length > 3 ? ruta(args, 3) : null);
                case "--servidor" -> servir(ruta(args, 1), ruta(args, 2), ruta(args, 3), args.length > 4 ? args[4] : null);
                default -> throw new IllegalArgumentException("Opción no válida: " + args[0]);
            }

        } catch (RuntimeException | IOException e) {
            // Aparte del resultado, que con -c puede ir a un archivo
            System.err.println("Error: " + e.getMessage());
            System.exit(1);
        }
    }

    // En una terminal sin colores se verían los códigos en vez del dibujo
    private static void mostrarLogo(Console consola) throws IOException {

        if (consola == null) {
            return;
        }

        boolean colores = System.getenv("WT_SESSION") != null
                || !Set.of("", "dumb").contains(Objects.requireNonNullElse(System.getenv("TERM"), ""));

        if (colores && consola.charset().newEncoder().canEncode('▀')) {
            try (InputStream logo = Main.class.getResourceAsStream("logo.txt")) {
                System.out.print(new String(logo.readAllBytes(), StandardCharsets.UTF_8));
            }
        }

        System.out.println("GeraSQL");
    }

    private static Path ruta(String[] args, int posicion) {
        return Path.of(texto(args, posicion));
    }

    private static String texto(String[] args, int posicion) {

        if (posicion >= args.length) {
            throw new IllegalArgumentException(
                    "Uso: [--jobs | --conectar [SOCKET o IP:PUERTO] [-h IP] [-p PUERTO] [-U USUARIO] [-c SQL]"
                            + " | --preparar BASE LLAVE [CARPETA] | --servidor BASE LLAVE SOCKET [IP:PUERTO]]"
            );
        }

        return args[posicion];
    }

    private static final Pattern DIRECCION = Pattern.compile("\\[?([^/\\\\]+?)]?:(\\d{1,5})");

    // null si no es IP:PUERTO
    static InetSocketAddress direccion(String texto) {
        Matcher partes = DIRECCION.matcher(texto);
        return partes.matches() ? new InetSocketAddress(partes.group(1), Integer.parseInt(partes.group(2))) : null;
    }

    // A qué servidor conectarse y con quién. Con sql, ejecuta esa instrucción y termina
    private record Destino(String servidor, String usuario, String sql) {

        static Destino leer(String[] args, int desde) {

            String servidor = null;
            String host = null;
            String puerto = null;
            String usuario = null;
            String sql = null;

            for (int i = desde; i < args.length; i++) {
                switch (args[i]) {
                    case "-h" -> host = texto(args, ++i);
                    case "-p" -> puerto = texto(args, ++i);
                    case "-U" -> usuario = texto(args, ++i);
                    case "-c" -> sql = texto(args, ++i);
                    default -> {
                        if (args[i].startsWith("-") || servidor != null) {
                            throw new IllegalArgumentException("Opción no válida: " + args[i]);
                        }
                        servidor = args[i];
                    }
                }
            }

            if (host == null && puerto == null) {
                return new Destino(servidor == null ? "/run/gerasql/socket" : servidor, usuario, sql);
            }

            if (servidor != null) {
                throw new IllegalArgumentException("Indica el servidor una sola vez: " + servidor + " o -h y -p");
            }

            servidor = (host == null ? "127.0.0.1" : host) + ":" + (puerto == null ? "5454" : puerto);

            // Si no, se tomaría por la ruta de un socket
            if (direccion(servidor) == null) {
                throw new IllegalArgumentException("IP o puerto no válidos: " + servidor);
            }

            return new Destino(servidor, usuario, sql);
        }
    }

    // soloJobs, para el cron del sistema: ejecuta los jobs pendientes y termina
    private static void abrirArchivo(Console consola, Scanner scanner, boolean soloJobs) {

        try (Executor executor = new Executor(Path.of("gerasql.db"))) {

            if (soloJobs && executor.sinUsuarios()) {
                throw new IllegalStateException("La base de datos todavía no tiene usuarios");
            }

            exigirAcceso(consola, scanner, executor);

            if (soloJobs) {
                System.out.println("Jobs ejecutados: " + executor.ejecutarJobs(Instant.now()));
                return;
            }

            iniciarJobs(executor);
            repl(scanner, executor, consola == null);
        }
    }

    private static void conectar(Console consola, Scanner scanner, Destino opciones) throws IOException {

        String destino = opciones.servidor();
        String sql = opciones.sql();

        // No es GERASQL_PASSWORD: esa es la del administrador al crear el contenedor, y pudo cambiar
        String guardada = System.getenv("GERASQL_CLIENTE_PASSWORD");

        // Sin consola, las preguntas se mezclarían con el resultado y la contraseña se vería al escribirla
        if (sql != null && consola == null && (opciones.usuario() == null || guardada == null)) {
            throw new IllegalArgumentException(
                    "Para usar -c en un script o redirigir su salida, indica -U y la variable GERASQL_CLIENTE_PASSWORD");
        }

        if (sql == null) {
            mostrarLogo(consola);
        }

        InetSocketAddress direccion = direccion(destino);
        Path archivo = Path.of(System.getProperty("user.home"), ".gerasql-servidores");
        Properties conocidos = new Properties();

        if (Files.exists(archivo)) {
            try (Reader entrada = Files.newBufferedReader(archivo)) {
                conocidos.load(entrada);
            }
        }

        int guardados = conocidos.size();

        if (sql != null && direccion != null && conocidos.getProperty(destino + ".clave") == null) {
            throw new IllegalStateException("Conéctate primero a " + destino
                    + " sin -c, para comprobar su huella y guardar la clave de red");
        }

        try (Cliente cliente = direccion == null
                ? new Cliente(Path.of(destino))
                : conectarPorRed(consola, scanner, destino, direccion, conocidos)) {

            for (int intento = 0; intento < 3; intento++) {

                String usuario = opciones.usuario() != null
                        ? opciones.usuario() : leer(consola, scanner, "Usuario: ", false);
                String password = guardada != null ? guardada : leer(consola, scanner, "Contraseña: ", true);

                if (usuario == null || password == null) {
                    return;
                }

                boolean correcta = cliente.iniciarSesion(usuario, password);

                // Si respondió, aunque sea que no, la clave de red es la suya
                if (conocidos.size() != guardados) {
                    StringWriter salida = new StringWriter();
                    conocidos.store(salida, "Huellas y claves de red de servidores GeraSQL");
                    Pager.guardarSecreto(archivo, salida.toString());
                    guardados = conocidos.size();
                }

                if (correcta && sql != null) {
                    ejecutar(cliente, sql.trim());
                    return;
                }

                if (correcta) {
                    repl(scanner, cliente, consola == null);
                    return;
                }

                // Repetir la misma solo serviría para bloquear al usuario
                if (guardada != null) {
                    throw new IllegalStateException("Usuario o contraseña incorrectos");
                }

                System.err.println("Error: usuario o contraseña incorrectos");
            }

            throw new IllegalStateException("No se inició sesión");
        }
    }

    // La primera vez muestra la huella del servidor; después exige que sea la misma
    private static Cliente conectarPorRed(
            Console consola, Scanner scanner, String destino, InetSocketAddress direccion, Properties conocidos
    ) throws IOException {

        String huella = conocidos.getProperty(destino);
        String clave = conocidos.getProperty(destino + ".clave");

        try {

            if (huella == null) {
                huella = aceptarHuella(consola, scanner, destino, direccion);
            }

            if (clave == null) {

                clave = leer(consola, scanner, "Clave de red (está en el servidor, en el archivo .red): ", true);

                if (clave == null) {
                    throw new IllegalStateException("Conexión cancelada");
                }
            }

            Cliente cliente = new Cliente(direccion, huella, clave);

            conocidos.setProperty(destino, huella);
            conocidos.setProperty(destino + ".clave", clave);

            return cliente;

        } catch (Tls.HuellaDesconocida e) {
            throw new IllegalStateException("La huella de " + destino + " cambió: alguien podría estar suplantando "
                    + "al servidor. Si lo reinstalaste, borra sus líneas de .gerasql-servidores, en tu carpeta");
        } catch (ConnectException | SocketTimeoutException e) {
            throw new IOException("No se pudo conectar con " + destino + ": " + e.getMessage(), e);
        }
    }

    private static String aceptarHuella(
            Console consola, Scanner scanner, String destino, InetSocketAddress direccion
    ) throws IOException {

        String huella = Tls.leerHuella(direccion);

        System.out.println("Primera conexión con " + destino + ". Huella del servidor:");
        System.out.println(huella);

        if (!"si".equalsIgnoreCase(leer(consola, scanner, "¿Es la que muestra el servidor? (si/no): ", false))) {
            throw new IllegalStateException("Conexión cancelada");
        }

        return huella;
    }

    private static Path certificado(Path llave) {
        return Path.of(llave + ".p12");
    }

    // Crea la base si no existe, y la llave con la que la abrirá el servidor
    // inicio es una carpeta con archivos .sql que se ejecutan la primera vez, o null
    private static void preparar(
            Console consola, Scanner scanner, Path base, Path llave, Path inicio
    ) throws IOException {
        try (Executor executor = new Executor(base)) {
            exigirAcceso(consola, scanner, executor);
            executor.crearLlaveServidor(llave);

            // Conservarlo evita que los clientes tengan que volver a aceptar la huella
            if (!Files.exists(certificado(llave))) {

                if (inicio != null) {
                    Respaldo.iniciar(executor, inicio);
                }

                Tls.crearCertificado(certificado(llave));
            }

            System.out.println("Base preparada para el servidor. Su huella es " + Tls.huella(certificado(llave)));
        }
    }

    // red es IP:PUERTO, o null para atender solo a este equipo
    private static void servir(Path base, Path llave, Path socket, String red) throws IOException {

        if (red != null && direccion(red) == null) {
            throw new IllegalArgumentException("Se esperaba IP:PUERTO y se recibió " + red);
        }

        Executor executor = new Executor(base, Path.of(llave + ".testigo"));

        executor.abrirConLlave(Files.readString(llave).trim().toCharArray());

        Servidor servidor = new Servidor(executor, socket, Duration.ofMinutes(1), Duration.ofSeconds(30));

        Runtime.getRuntime().addShutdownHook(new Thread(servidor::close));

        Path replica = Path.of(llave + ".replica");

        if (Files.exists(replica)) {
            Replica.seguir(executor, base, replica);
        } else {
            Replica.dejar(base);
            iniciarJobs(executor);
        }

        System.out.println("GeraSQL escucha en " + socket);

        if (red != null) {

            Path claveDeRed = Path.of(llave + ".red");

            if (!Files.exists(claveDeRed)) {
                Pager.guardarSecreto(claveDeRed, ClaveDeRed.generar());
            }

            // En Docker, para los contenedores que compartan ese volumen. No lleva contraseñas de usuarios
            String conexion = System.getenv("GERASQL_CONEXION");

            if (conexion != null) {
                Files.writeString(Path.of(conexion), "HUELLA=" + Tls.huella(certificado(llave))
                        + "\nCLAVE_DE_RED=" + Files.readString(claveDeRed).trim() + "\n");
            }

            servidor.escucharRed(direccion(red), certificado(llave), Files.readString(claveDeRed));
            System.out.println("También en " + red + ", con la huella " + Tls.huella(certificado(llave)));
            System.out.println("Los otros equipos necesitan la clave de red que está en " + claveDeRed);
        }

        // Con usuario y contraseña, pero sin la clave de red: por eso hay que pedirlo
        String postgres = System.getenv("GERASQL_POSTGRES");

        if (postgres != null && !postgres.isBlank()) {

            if (direccion(postgres) == null) {
                throw new IllegalArgumentException("GERASQL_POSTGRES debe ser IP:PUERTO y se recibió " + postgres);
            }

            servidor.escucharPostgres(direccion(postgres), certificado(llave));
            System.out.println("También en " + postgres + ", para programas de PostgreSQL con TLS");
        }

        servidor.atender();
    }

    private static void exigirAcceso(Console consola, Scanner scanner, Executor executor) {

        if (!acceder(consola, scanner, executor)) {
            throw new IllegalStateException("No se inició sesión. Solo los administradores pueden abrir el archivo directamente");
        }

        if (executor.getCopiaAnterior() != null) {
            System.out.println("Formato actualizado. La versión anterior está en " + executor.getCopiaAnterior());
            System.out.println("Bórrala cuando compruebes tus datos"
                    + (executor.getCopiaAnterior().toString().endsWith(".v4.db") ? "." : ": cualquier usuario puede descifrarla."));
        }
    }

    // Mientras el programa está abierto, revisa los jobs cada pocos segundos
    static void iniciarJobs(Executor executor) {

        Thread hilo = new Thread(() -> {
            try {
                // Tras un error de escritura no se puede seguir
                while (!executor.isFallido()) {

                    try {
                        executor.ejecutarJobs(Instant.now());
                    } catch (RuntimeException | Error e) {
                        System.err.println("No se pudieron ejecutar los jobs, se intentará otra vez: " + e);
                    }

                    Thread.sleep(10_000);
                }

                System.err.println("Los jobs se detuvieron: hubo un error de escritura");

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        hilo.setDaemon(true);
        hilo.start();
    }

    private static boolean acceder(Console consola, Scanner scanner, Executor executor) {

        boolean crear = executor.sinUsuarios();

        if (crear) {
            System.out.println("La base de datos no tiene usuarios. Crea el administrador.");
            System.out.println("Si se pierden todas las contraseñas, los datos NO se pueden recuperar.");
        }

        for (int intento = 0; intento < 3; intento++) {

            String usuario = leer(consola, scanner, "Usuario: ", false);
            String password = leer(consola, scanner, "Contraseña: ", true);

            if (usuario == null || password == null) {
                return false;
            }

            if (!crear) {

                if (executor.iniciarSesion(usuario, password.toCharArray())) {
                    return true;
                }

                System.out.println("Error: usuario o contraseña incorrectos");
                continue;
            }

            if (!password.equals(leer(consola, scanner, "Repite la contraseña: ", true))) {
                System.out.println("Error: las contraseñas no coinciden");
                continue;
            }

            try {

                Path respaldo = executor.crearAdministrador(usuario, password.toCharArray());

                if (respaldo != null) {
                    System.out.println("Base de datos cifrada. La original SIN CIFRAR está en " + respaldo);
                    System.out.println("Bórrala cuando compruebes que tus datos están bien.");
                }

                return true;

            } catch (IllegalArgumentException e) {
                System.out.println("Error: " + e.getMessage());
            }
        }

        return false;
    }

    // Devuelve null al terminar la entrada. En una consola real la contraseña no se muestra
    private static String leer(Console consola, Scanner scanner, String mensaje, boolean oculto) {

        if (consola == null) {
            System.out.print(mensaje);
            return scanner.hasNextLine() ? scanner.nextLine().trim() : null;
        }

        if (!oculto) {
            String linea = consola.readLine(mensaje);
            return linea == null ? null : linea.trim();
        }

        char[] password = consola.readPassword(mensaje);

        return password == null ? null : new String(password);
    }

    // Lee hasta "/" aunque haya errores: si no, las líneas restantes se ejecutarían sueltas
    private static String leerPrograma(Scanner scanner, String primera) {

        StringBuilder programa = new StringBuilder(primera);

        while (true) {

            System.out.print("(/ para terminar) > ");

            if (!scanner.hasNextLine()) {
                return null;
            }

            String linea = scanner.nextLine();

            if (linea.trim().equals("/")) {
                return programa.toString();
            }

            programa.append('\n').append(linea);
        }
    }

    private static void respaldar(Conexion conexion, String input) throws IOException {

        Matcher partes = RESPALDO.matcher(input);

        if (!partes.matches()) {
            throw new IllegalArgumentException(
                    "Usa EXPORT DATABASE TO 'archivo.sql' o IMPORT DATABASE FROM 'archivo.sql'"
            );
        }

        Path archivo = Path.of(partes.group(2)).toAbsolutePath();

        if (Character.toUpperCase(input.charAt(0)) == 'E') {
            Respaldo.exportar(conexion, archivo);
            System.out.println("Base exportada en " + archivo);
            System.out.println("Los datos van SIN CIFRAR, y no incluye usuarios ni permisos.");
            System.out.println("Los programas y tareas de quien no es administrador van como comentarios: revísalos antes de activarlos.");
        } else {
            System.out.println("Instrucciones importadas: " + Respaldo.importar(conexion, archivo));
        }
    }

    private static void ejecutar(Conexion conexion, String input) throws IOException {

        if (input.matches("(?i)(EXPORT|IMPORT)\\b.*")) {
            respaldar(conexion, input);
            return;
        }

        conexion.execute(input, System.out::print);
        System.out.println();
    }

    // esArchivo: la entrada no es una persona, que vería los errores. Entonces se sale con 1 si hubo alguno
    private static void repl(Scanner scanner, Conexion conexion, boolean esArchivo) {

        int fallos = 0;

        while (true) {

            System.out.print(conexion.isEnTransaccion() ? "GeraSQL* > " : "GeraSQL > ");

            // Fin de la entrada (Ctrl+Z / Ctrl+D)
            if (!scanner.hasNextLine()) {
                break;
            }

            String input = scanner.nextLine().trim();

            if (input.isEmpty() || input.startsWith("--")) {
                continue;
            }

            if (input.equals(".exit")) {
                break;
            }

            if (Respaldo.PROGRAMA.matcher(input).lookingAt() && !Respaldo.estaCompleto(input)) {

                input = leerPrograma(scanner, input);

                if (input == null) {
                    System.out.println("\nError: falta la línea con / al final del programa");
                    fallos++;
                    break;
                }
            }

            try {

                ejecutar(conexion, input);

            } catch (UncheckedIOException e) {

                // Sin servidor o sin disco no se puede seguir
                throw e;

            } catch (Exception e) {

                // Puede fallar cuando ya se mostró una parte del resultado
                System.out.println("\nError: " + e.getMessage());
                fallos++;
            }
        }

        if (esArchivo && fallos > 0) {
            throw new IllegalStateException("Instrucciones que fallaron: " + fallos);
        }
    }
}
