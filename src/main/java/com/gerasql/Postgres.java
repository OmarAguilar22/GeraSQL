package com.gerasql;

import com.gerasql.lexer.app.Lexer;
import com.gerasql.lexer.dto.Token;
import com.gerasql.parser.dto.Expression;
import com.gerasql.storage.Blob;
import com.gerasql.storage.Json;
import com.gerasql.storage.Tipos;

import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.net.Socket;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// El protocolo 3.0 de PostgreSQL, para los programas que ya saben hablarlo. Cada mensaje es [ tipo | longitud | datos ].
// Solo con TLS, pero sin la capa de ClaveDeRed: esos programas no la conocen
class Postgres implements Closeable {

    private static final int SSL = 80877103;
    private static final int GSS = 80877104;
    private static final int CANCELAR = 80877102;

    private static final int MAX_INICIO = 10_000;
    private static final int MAX_PREPARADAS = 1000;

    private static final LocalDate EPOCA = LocalDate.of(2000, 1, 1);

    // El número con el que PostgreSQL conoce a cada tipo
    private static final Map<String, Integer> OIDS = Map.ofEntries(
            Map.entry("INT", 23), Map.entry("BIGINT", 20), Map.entry("DECIMAL", 1700), Map.entry("FLOAT", 701),
            Map.entry("TEXT", 25), Map.entry("BOOL", 16), Map.entry("DATE", 1082), Map.entry("TIMESTAMP", 1114),
            Map.entry("TIMESTAMPTZ", 1184), Map.entry("UUID", 2950), Map.entry("JSON", 3802), Map.entry("BLOB", 17));

    // Los de los parámetros con un tipo conocido. Los demás toman el de lo que tengan al lado
    private static final Map<Integer, String> TIPOS = Map.ofEntries(
            Map.entry(21, "INT"), Map.entry(23, "INT"), Map.entry(20, "BIGINT"), Map.entry(1700, "DECIMAL"),
            Map.entry(700, "FLOAT"), Map.entry(701, "FLOAT"), Map.entry(16, "BOOL"), Map.entry(1082, "DATE"),
            Map.entry(1114, "TIMESTAMP"), Map.entry(1184, "TIMESTAMPTZ"), Map.entry(2950, "UUID"),
            Map.entry(114, "JSON"), Map.entry(3802, "JSON"), Map.entry(17, "BLOB"));

    // Lo que se puede cambiar con SET sin que aquí tenga efecto. Cualquier otra cosa es un error: que parezca aceptada
    // engañaría al programa
    private static final Set<String> SIN_EFECTO = Set.of(
            "CLIENT_MIN_MESSAGES", "DATESTYLE", "EXTRA_FLOAT_DIGITS", "APPLICATION_NAME", "STATEMENT_TIMEOUT", "LOCK_TIMEOUT",
            "IDLE_IN_TRANSACTION_SESSION_TIMEOUT", "INTERVALSTYLE", "BYTEA_OUTPUT");

    private static final Pattern COMENTARIO = Pattern.compile(
            "(?s)(?<![\\p{L}\\p{Nd}_])[Ee]'(?:[^'\\\\]|\\\\.)*+'|'[^']*+'|\"[^\"]*+\"|/\\*.*?\\*/|--[^\n]*+");

    private static final Pattern CANTIDAD = Pattern.compile("Registros (insertados|actualizados|eliminados): (\\d+)");

    private static class Error extends RuntimeException {

        private final String codigo;

        Error(String codigo, String mensaje) {
            super(mensaje);
            this.codigo = codigo;
        }
    }

    private record Preparada(String sql, List<Token> tokens, int[] tipos) {
    }

    private record Portal(Preparada preparada, List<Expression.Literal> valores, short[] formatos) {
    }

    private final Servidor servidor;
    private final Socket socket;
    private final SSLSocketFactory tls;

    private DataInputStream entrada;
    private DataOutputStream salida;

    private Executor.Sesion sesion;

    // Como en PostgreSQL: tras un error, la transacción solo admite ROLLBACK
    private boolean fallida;

    private final Map<String, Preparada> preparadas = new HashMap<>();
    private final Map<String, Portal> portales = new HashMap<>();

    // El que espera a Execute para decir qué columnas tiene: así la consulta se ejecuta una sola vez
    private Portal porDescribir;

    // Llegó en un solo mensaje, sin preparar
    private boolean simple;

    Postgres(Servidor servidor, Socket socket, SSLSocketFactory tls) {
        this.servidor = servidor;
        this.socket = socket;
        this.tls = tls;
    }

    // Cierra la conexión de red directamente: cerrar la de TLS puede bloquearse si el otro lado no lee
    @Override
    public void close() throws IOException {
        socket.close();
    }

    // =====================================
    // MENSAJES
    // =====================================

    private static class Mensaje {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final DataOutputStream datos = new DataOutputStream(bytes);

        Mensaje entero(int valor) throws IOException {
            datos.writeInt(valor);
            return this;
        }

        Mensaje corto(int valor) throws IOException {
            datos.writeShort(valor);
            return this;
        }

        Mensaje octeto(int valor) throws IOException {
            datos.writeByte(valor);
            return this;
        }

        // Termina en un byte 0
        Mensaje texto(String valor) throws IOException {
            datos.write(valor.replace('\0', ' ').getBytes(StandardCharsets.UTF_8));
            return octeto(0);
        }

        Mensaje valor(byte[] valor) throws IOException {
            datos.writeInt(valor == null ? -1 : valor.length);
            datos.write(valor == null ? new byte[0] : valor);
            return this;
        }
    }

    private void enviar(char tipo, Mensaje mensaje) throws IOException {
        salida.writeByte(tipo);
        salida.writeInt(mensaje.bytes.size() + 4);
        mensaje.bytes.writeTo(salida);
    }

    private void enviar(char tipo) throws IOException {
        enviar(tipo, new Mensaje());
    }

    private static ByteBuffer leer(DataInputStream entrada, int maximo) throws IOException {

        int longitud = entrada.readInt() - 4;

        if (longitud < 0 || longitud > maximo) {
            throw new IOException("Mensaje demasiado largo");
        }

        byte[] bytes = new byte[longitud];
        entrada.readFully(bytes);

        return ByteBuffer.wrap(bytes);
    }

    private static String texto(ByteBuffer datos) {

        int inicio = datos.position();

        while (datos.get() != 0) {
            // Hasta el final del texto
        }

        return new String(datos.array(), inicio, datos.position() - inicio - 1, StandardCharsets.UTF_8);
    }

    // =====================================
    // INICIO DE SESIÓN
    // =====================================

    // Devuelve null si no inició sesión
    Executor.Sesion entrar(String origen) throws IOException {
        try {
            return servidor.conEspera(this, () -> negociar(origen));
        } catch (BufferUnderflowException e) {
            throw new IOException("Mensaje incompleto", e);
        }
    }

    private Executor.Sesion negociar(String origen) throws IOException {
        // Sin búfer: lo que siga a la petición de TLS ya es de TLS
        entrada = new DataInputStream(socket.getInputStream());
        salida = new DataOutputStream(socket.getOutputStream());

        boolean cifrada = false;

        for (int intento = 0; intento < 3; intento++) {

            ByteBuffer datos = leer(entrada, MAX_INICIO);
            int codigo = datos.getInt();

            if (codigo == CANCELAR) {
                return null;
            }

            if (codigo == GSS || codigo == SSL && cifrada) {
                salida.writeByte('N');
                continue;
            }

            if (codigo == SSL) {
                salida.writeByte('S');
                Socket seguro = Tls.cifrar(tls, socket);
                entrada = new DataInputStream(new BufferedInputStream(seguro.getInputStream()));
                salida = new DataOutputStream(new BufferedOutputStream(seguro.getOutputStream(), 1 << 16));
                cifrada = true;
                continue;
            }

            if (!cifrada) {
                rechazar("28000", "GeraSQL solo admite conexiones con TLS: activa ssl en tu programa");
                return null;
            }

            if (codigo >>> 16 != 3) {
                rechazar("0A000", "Versión de protocolo no compatible: el servidor usa la 3.0");
                return null;
            }

            if ((codigo & 0xffff) != 0) {
                enviar('v', new Mensaje().entero(0).entero(0));
            }

            return identificar(datos, origen);
        }

        return null;
    }

    private Executor.Sesion identificar(ByteBuffer datos, String origen) throws IOException {

        Map<String, String> opciones = new HashMap<>();

        for (String nombre = texto(datos); !nombre.isEmpty(); nombre = texto(datos)) {
            opciones.put(nombre, texto(datos));
        }

        // La contraseña tal cual: va dentro de TLS
        enviar('R', new Mensaje().entero(3));
        salida.flush();

        if (entrada.readByte() != 'p') {
            throw new IOException("Se esperaba la contraseña");
        }

        sesion = servidor.autenticar(opciones.getOrDefault("user", "").toUpperCase(Locale.ROOT),
                texto(leer(entrada, MAX_INICIO)).toCharArray(), origen);

        if (sesion == null) {
            rechazar("28P01", "Usuario o contraseña incorrectos");
            return null;
        }

        try {
            orden("SET TIME ZONE '" + opciones.getOrDefault("TimeZone", "UTC").replace("'", "''") + "'");
        } catch (IllegalArgumentException e) {
            rechazar("22023", e.getMessage());
            return null;
        }


        return sesion;
    }

    void rechazar(String codigo, String mensaje) throws IOException {
        enviarError(codigo, "FATAL", mensaje);
        salida.flush();
    }

    private void enviarError(String codigo, String gravedad, String mensaje) throws IOException {
        enviar('E', new Mensaje().octeto('S').texto(gravedad).octeto('V').texto(gravedad)
                .octeto('C').texto(codigo).octeto('M').texto(mensaje).octeto(0));
    }

    // =====================================
    // INSTRUCCIONES
    // =====================================

    void atender() throws IOException {

        sesion.setJson(true);

        servidor.conEspera(this, () -> {

            enviar('R', new Mensaje().entero(0));

            for (Map.Entry<String, String> dato : Map.of("server_version", "15.0", "server_encoding", "UTF8", "client_encoding",
                    "UTF8", "DateStyle", "ISO, MDY", "integer_datetimes", "on", "standard_conforming_strings", "on").entrySet()) {
                enviar('S', new Mensaje().texto(dato.getKey()).texto(dato.getValue()));
            }

            enviar('K', new Mensaje().entero(0).entero(0));
            listo();
            return null;
        });

        // Tras un error, lo que ya venía detrás no se ejecuta
        boolean saltar = false;

        while (true) {

            int tipo;
            ByteBuffer datos;

            try {
                tipo = enTransaccion() ? servidor.conEspera(this, entrada::readUnsignedByte) : entrada.readUnsignedByte();
                datos = servidor.conEspera(this, () -> leer(entrada, Canal.MAX_PETICION));
            } catch (EOFException e) {
                return;
            }

            if (tipo == 'X') {
                return;
            }

            if (saltar && tipo != 'S') {
                continue;
            }

            saltar = false;
            boolean dentro = enTransaccion();

            try {

                // Nadie pidió ejecutar lo que se iba a describir
                if (porDescribir != null && tipo != 'E') {
                    Portal portal = porDescribir;
                    porDescribir = null;
                    describir(portal.preparada(), portal.valores(), portal.formatos());
                }

                mensaje(tipo, datos);

            } catch (Desconectado e) {
                throw e.getCause();
            } catch (RuntimeException e) {

                servidor.comprobarDisco();
                porDescribir = null;
                fallida |= dentro || enTransaccion();
                enviarError(codigo(e), "ERROR", String.valueOf(e.getMessage()));

                // Una instrucción simple termina aquí; las demás, en Sync
                saltar = tipo != 'Q' && tipo != 'S';
            }

            servidor.comprobarDisco();

            if (tipo == 'Q' || tipo == 'S') {
                listo();
            }
        }
    }

    private static class Desconectado extends UncheckedIOException {
        Desconectado(IOException e) {
            super(e);
        }
    }

    private boolean enTransaccion() {
        return fallida || sesion.isEnTransaccion();
    }

    private void listo() throws IOException {
        enviar('Z', new Mensaje().octeto(fallida ? 'E' : enTransaccion() ? 'T' : 'I'));
        vaciar();
    }

    private void vaciar() throws IOException {
        servidor.conEspera(this, () -> {
            salida.flush();
            return null;
        });
    }

    private void mensaje(int tipo, ByteBuffer datos) throws IOException {
        simple = tipo == 'Q';
        switch (tipo) {
            case 'Q' -> {
                String sql = sinComentarios(texto(datos));
                List<List<Token>> partes = separar(Lexer.analizar(sql));
                if (partes.isEmpty()) {
                    enviar('I');
                }
                // shortcut: cada una se confirma por su cuenta, usar BEGIN si deben ser todas o ninguna
                for (List<Token> parte : partes) {
                    ejecutar(new Preparada(sql, parte, new int[0]), List.of(), new short[0], true);
                }
            }
            case 'P' -> preparar(datos);
            case 'B' -> enlazar(datos);
            case 'D' -> {
                char que = (char) datos.get();
                String nombre = texto(datos);
                if (que == 'P') {
                    porDescribir = buscar(portales, nombre, "34000", "el portal");
                } else {
                    Preparada preparada = buscar(preparadas, nombre, "26000", "la instrucción preparada");
                    Mensaje parametros = new Mensaje().corto(preparada.tipos().length);
                    for (int oid : preparada.tipos()) {
                        parametros.entero(oid == 0 ? OIDS.get("TEXT") : oid);
                    }
                    enviar('t', parametros);
                    List<Expression.Literal> nulos = new ArrayList<>();
                    for (int oid : preparada.tipos()) {
                        nulos.add(new Expression.Literal(null, true));
                    }
                    describir(preparada, nulos, new short[0]);
                }
            }
            case 'E' -> {
                Portal portal = buscar(portales, texto(datos), "34000", "el portal");
                boolean columnas = porDescribir != null;
                porDescribir = null;
                // shortcut: envía todas las filas aunque pida unas cuantas, guardar el resto si algún programa las cuenta
                ejecutar(portal.preparada(), portal.valores(), portal.formatos(), columnas);
            }
            case 'C' -> {
                char que = (char) datos.get();
                (que == 'P' ? portales : preparadas).remove(texto(datos));
                enviar('3');
            }
            case 'H' -> vaciar();
            case 'S' -> portales.clear();
            default -> throw new Error("08P01", "Mensaje no admitido: " + (char) tipo);
        }
    }

    private static <T> T buscar(Map<String, T> donde, String nombre, String codigo, String que) {
        T encontrado = donde.get(nombre);
        if (encontrado == null) {
            throw new Error(codigo, "No existe " + que + " " + nombre);
        }
        return encontrado;
    }

    private static String sinComentarios(String sql) {
        return COMENTARIO.matcher(sql).replaceAll(
                parte -> parte.group().startsWith("--") ? " " : Matcher.quoteReplacement(parte.group()));
    }

    // El cuerpo de un programa lleva ';': va hasta el final, y solo
    private static List<List<Token>> separar(List<Token> tokens) {

        List<List<Token>> partes = new ArrayList<>();
        List<Token> parte = new ArrayList<>();

        for (Token token : tokens) {

            boolean programa = !parte.isEmpty() && esPrograma(parte);

            if (programa && !partes.isEmpty()) {
                throw new Error("0A000", "Una función, procedimiento, trigger o bloque debe enviarse solo");
            }

            if (token.getTipo().equals("EOF") || token.getTipo().equals("SEMICOLON") && !programa) {
                if (!parte.isEmpty()) {
                    parte.add(new Token("EOF", ""));
                    partes.add(parte);
                    parte = new ArrayList<>();
                }
            } else {
                parte.add(token);
            }
        }

        return partes;
    }

    private static String palabra(List<Token> tokens, int k) {
        return k < tokens.size() && !tokens.get(k).getTipo().equals("STRING") ? tokens.get(k).getValor().toUpperCase(Locale.ROOT) : "";
    }

    private static boolean esPrograma(List<Token> tokens) {

        int k = palabra(tokens, 1).equals("OR") ? 3 : 1;

        return Set.of("DO", "DECLARE").contains(palabra(tokens, 0)) || palabra(tokens, 0).equals("CREATE")
                && Set.of("FUNCTION", "PROCEDURE", "TRIGGER", "PACKAGE", "JOB").contains(palabra(tokens, k));
    }

    private void preparar(ByteBuffer datos) throws IOException {

        String nombre = texto(datos);
        String sql = sinComentarios(texto(datos));
        List<List<Token>> partes = separar(Lexer.analizar(sql));

        if (partes.size() > 1) {
            throw new Error("42601", "Solo se puede preparar una instrucción cada vez");
        }

        if (preparadas.size() >= MAX_PREPARADAS) {
            throw new Error("53400", "Hay demasiadas instrucciones preparadas");
        }

        List<Token> tokens = partes.isEmpty() ? List.of() : partes.get(0);
        int cuantos = Math.max(0, datos.getShort());

        int mayor = tokens.stream().filter(t -> t.getTipo().equals("PARAM") && t.getValor().length() < 6)
                .mapToInt(t -> Integer.parseInt(t.getValor())).max().orElse(0);

        int[] tipos = new int[Math.min(Math.max(mayor, cuantos), Short.MAX_VALUE)];

        for (int i = 0; i < cuantos; i++) {
            tipos[i] = datos.getInt();
        }

        preparadas.put(nombre, new Preparada(sql, tokens, tipos));
        enviar('1');
    }

    private void enlazar(ByteBuffer datos) throws IOException {

        String nombre = texto(datos);
        Preparada preparada = buscar(preparadas, texto(datos), "26000", "la instrucción preparada");

        short[] formatos = formatos(datos);
        List<Expression.Literal> valores = new ArrayList<>();
        int cuantos = datos.getShort();

        if (cuantos != preparada.tipos().length) {
            throw new Error("08P01", "La instrucción necesita " + preparada.tipos().length + " valores y se recibieron " + cuantos);
        }

        for (int i = 0; i < cuantos; i++) {

            int longitud = datos.getInt();

            if (longitud > datos.remaining()) {
                throw new IOException("Mensaje incompleto");
            }

            byte[] bytes = longitud < 0 ? null : new byte[longitud];

            if (bytes != null) {
                datos.get(bytes);
            }

            valores.add(parametro(bytes, preparada.tipos()[i], formato(formatos, i) == 1));
        }

        if (portales.size() >= MAX_PREPARADAS) {
            throw new Error("53400", "Hay demasiados portales abiertos");
        }

        portales.put(nombre, new Portal(preparada, valores, formatos(datos)));
        enviar('2');
    }

    private static short[] formatos(ByteBuffer datos) {
        short[] formatos = new short[Math.max(0, datos.getShort())];
        datos.asShortBuffer().get(formatos);
        datos.position(datos.position() + formatos.length * 2);
        return formatos;
    }

    // Uno solo vale para todos, y ninguno es texto
    private static int formato(short[] formatos, int k) {
        return formatos.length == 0 ? 0 : formatos[formatos.length == 1 ? 0 : k];
    }

    private static Expression.Literal parametro(byte[] bytes, int oid, boolean binario) {

        if (bytes == null) {
            return new Expression.Literal(null, true);
        }

        String tipo = TIPOS.get(oid);

        // Un texto
        if (!binario || tipo == null) {

            if (binario && !Set.of(0, 25, 1043, 1042, 705).contains(oid)) {
                throw new Error("0A000", "Tipo de parámetro no admitido: " + oid);
            }

            String texto = new String(bytes, StandardCharsets.UTF_8);

            return tipo == null ? new Expression.Literal(texto, true)
                    : new Expression.Literal(Tipos.convertir(texto, tipo, ZoneOffset.UTC));
        }

        ByteBuffer datos = ByteBuffer.wrap(bytes);

        return new Expression.Literal(switch (oid) {
            case 21 -> (int) datos.getShort();
            case 23 -> datos.getInt();
            case 20 -> datos.getLong();
            case 700 -> (double) datos.getFloat();
            case 701 -> datos.getDouble();
            case 16 -> datos.get() != 0;
            case 2950 -> new UUID(datos.getLong(), datos.getLong());
            case 1082 -> EPOCA.plusDays(datos.getInt());
            case 1114 -> EPOCA.atStartOfDay().plus(datos.getLong(), ChronoUnit.MICROS);
            case 1184 -> EPOCA.atStartOfDay().toInstant(ZoneOffset.UTC).plus(datos.getLong(), ChronoUnit.MICROS);
            case 17 -> Tipos.convertir("\\x" + HexFormat.of().formatHex(bytes), tipo, ZoneOffset.UTC);
            case 1700 -> numero(datos);
            case 114 -> Tipos.convertir(new String(bytes, StandardCharsets.UTF_8), tipo, ZoneOffset.UTC);
            // JSONB lleva delante su versión
            default -> Tipos.convertir(new String(bytes, 1, bytes.length - 1, StandardCharsets.UTF_8), tipo, ZoneOffset.UTC);
        });
    }

    // =====================================
    // EJECUCIÓN
    // =====================================

    // Las columnas que tendrá, sin ejecutarla
    private void describir(Preparada preparada, List<Expression.Literal> valores, short[] formatos) throws IOException {

        List<Token> tokens = preparada.tokens();
        String primera = palabra(tokens, 0);

        if (primera.equals("SHOW")) {
            ejecutarSinFilas(preparada, valores, formatos);
            return;
        }

        if (!Set.of("SELECT", "WITH", "(").contains(primera)) {
            if (tokens.stream().anyMatch(t -> t.getValor().equalsIgnoreCase("RETURNING"))) {
                throw new Error("0A000", "No se pueden saber las columnas de RETURNING sin ejecutar la instrucción");
            }
            enviar('n');
            return;
        }

        List<Token> envuelta = new ArrayList<>(Lexer.analizar("SELECT * FROM ("));
        envuelta.remove(envuelta.size() - 1);
        envuelta.addAll(tokens.subList(0, tokens.size() - 1));
        envuelta.addAll(Lexer.analizar(") AS descrita LIMIT 0"));

        ejecutarSinFilas(new Preparada(preparada.sql(), envuelta, preparada.tipos()), valores, formatos);
    }

    private void ejecutarSinFilas(Preparada preparada, List<Expression.Literal> valores, short[] formatos) throws IOException {
        boolean[] hecho = new boolean[1];
        sesion.execute(preparada.sql(), preparada.tokens(), valores, parte -> {
            try {
                if (!hecho[0]) {
                    hecho[0] = true;
                    enviarColumnas(columnas(parte.lines().findFirst().orElseThrow()), formatos);
                }
            } catch (IOException e) {
                throw new Desconectado(e);
            }
        });
    }

    private void ejecutar(Preparada preparada, List<Expression.Literal> valores, short[] formatos, boolean conColumnas) throws IOException {

        List<Token> tokens = preparada.tokens();

        if (tokens.isEmpty()) {
            if (conColumnas) {
                enviar('n');
            }
            enviar('I');
            return;
        }

        String primera = palabra(tokens, 0);
        String segunda = palabra(tokens, 1);

        if (fallida && !Set.of("ROLLBACK", "ABORT", "COMMIT", "END").contains(primera)) {
            throw new Error("25P02", "La transacción falló: solo admite ROLLBACK");
        }

        String propia = switch (primera) {
            case "BEGIN", "START" -> {
                comprobarAislamiento(tokens);
                orden("BEGIN");
                yield "BEGIN";
            }
            case "COMMIT", "END", "ROLLBACK", "ABORT" -> terminar(primera, tokens);
            case "SAVEPOINT", "RELEASE" -> throw new Error("0A000", "GeraSQL no tiene SAVEPOINT");
            case "SET" -> {
                cambiar(tokens);
                yield "SET";
            }
            case "DEALLOCATE", "DISCARD" -> {
                preparadas.clear();
                yield primera.equals("DISCARD") ? "DISCARD ALL" : "DEALLOCATE ALL";
            }
            default -> null;
        };

        if (propia != null) {
            if (conColumnas && !simple) {
                enviar('n');
            }
            enviar('C', new Mensaje().texto(propia));
            return;
        }

        if (primera.equals("SHOW") && mostrar(segunda, tokens, formatos, conColumnas)) {
            return;
        }

        Salida destino = new Salida(formatos, conColumnas);
        sesion.execute(preparada.sql(), tokens, valores, destino::recibir);
        destino.terminar(primera, segunda);
    }

    private void orden(String sql) {
        sesion.execute(sql, parte -> { });
    }

    private String terminar(String primera, List<Token> tokens) {

        if (tokens.stream().anyMatch(t -> t.getValor().equalsIgnoreCase("TO"))) {
            throw new Error("0A000", "GeraSQL no tiene SAVEPOINT");
        }

        boolean confirmar = !fallida && (primera.equals("COMMIT") || primera.equals("END"));

        fallida = false;

        // Como PostgreSQL, sin transacción no hace nada
        if (sesion.isEnTransaccion()) {
            orden(confirmar ? "COMMIT" : "ROLLBACK");
        }

        return confirmar ? "COMMIT" : "ROLLBACK";
    }

    // Cada instrucción ve lo último confirmado: prometer más daría resultados incorrectos sin avisar
    private static void comprobarAislamiento(List<Token> tokens) {
        for (Token token : tokens) {
            if (Set.of("SERIALIZABLE", "REPEATABLE").contains(token.getValor().toUpperCase(Locale.ROOT))) {
                throw new Error("0A000", "GeraSQL solo tiene el nivel de aislamiento READ COMMITTED");
            }
        }
    }

    private void cambiar(List<Token> tokens) {

        int k = Set.of("SESSION", "LOCAL").contains(palabra(tokens, 1)) ? 2 : 1;
        String nombre = palabra(tokens, k);
        String valor = tokens.stream().skip(k + 1).filter(t -> !t.getTipo().equals("EOF")).reduce((a, b) -> b).map(Token::getValor).orElse("");

        if (nombre.equals("TRANSACTION") || nombre.equals("CHARACTERISTICS")) {
            comprobarAislamiento(tokens);
            return;
        }

        if (nombre.equals("TIMEZONE") || nombre.equals("TIME") && palabra(tokens, k + 1).equals("ZONE")) {
            String zona = tokens.stream().filter(t -> t.getTipo().equals("STRING")).map(Token::getValor).findFirst().orElse(valor);
            sesion.execute("SET TIME ZONE '" + zona.replace("'", "''") + "'", parte -> { });
            return;
        }

        // Con otro valor, lo que el programa cree haber escapado no lo estaría
        boolean igual = nombre.equals("STANDARD_CONFORMING_STRINGS") && valor.equalsIgnoreCase("on")
                || nombre.equals("CLIENT_ENCODING") && valor.toUpperCase(Locale.ROOT).matches("UTF-?8|UNICODE")
                || nombre.equals("SEARCH_PATH") && tokens.stream().anyMatch(t -> t.getValor().equalsIgnoreCase("public"));

        if (!igual && !SIN_EFECTO.contains(nombre)) {
            throw new Error("0A000", "No se puede cambiar " + nombre.toLowerCase(Locale.ROOT));
        }
    }

    // false si es un SHOW de GeraSQL
    private boolean mostrar(String que, List<Token> tokens, short[] formatos, boolean conColumnas) throws IOException {

        String valor = switch (que) {
            case "SERVER_VERSION" -> "15.0";
            case "SERVER_VERSION_NUM" -> "150000";
            case "SERVER_ENCODING", "CLIENT_ENCODING" -> "UTF8";
            case "STANDARD_CONFORMING_STRINGS" -> "on";
            case "SEARCH_PATH" -> "public";
            case "DATESTYLE" -> "ISO, MDY";
            case "TRANSACTION_ISOLATION", "TRANSACTION" -> "read committed";
            default -> null;
        };

        if (valor == null) {
            return false;
        }

        Salida destino = new Salida(formatos, conColumnas);
        destino.recibir("[[" + Json.cadena(que.toLowerCase(Locale.ROOT)) + ",\"TEXT\"]]\n[" + Json.cadena(valor) + "]");
        destino.terminar("SHOW", "");

        return true;
    }

    private record Columna(String nombre, String tipo) {
    }

    private static List<Columna> columnas(String encabezado) {
        return new Json(encabezado).elementos().stream().map(Json::elementos)
                .map(par -> new Columna(par.get(0).comoTexto(), par.get(1).comoTexto())).toList();
    }

    private void enviarColumnas(List<Columna> columnas, short[] formatos) throws IOException {

        Mensaje mensaje = new Mensaje().corto(columnas.size());

        for (int k = 0; k < columnas.size(); k++) {
            mensaje.texto(columnas.get(k).nombre()).entero(0).corto(0).entero(OIDS.get(columnas.get(k).tipo()))
                    .corto(-1).entero(-1).corto(formato(formatos, k));
        }

        enviar('T', mensaje);
    }

    // Convierte los resultados en JSON de una sesión en mensajes
    private class Salida {

        private final short[] formatos;
        private final boolean conColumnas;
        private final StringBuilder avisos = new StringBuilder();

        // null si no devuelve filas
        private List<Columna> columnas;
        private long filas;

        Salida(short[] formatos, boolean conColumnas) {
            this.formatos = formatos;
            this.conColumnas = conColumnas;
        }

        // Un cliente que no lee no debe retener una versión antigua de los datos
        void recibir(String parte) {
            try {
                servidor.conEspera(Postgres.this, () -> {
                    for (String linea : parte.split("\n")) {
                        linea(linea);
                    }
                    return null;
                });
            } catch (IOException e) {
                throw new Desconectado(e);
            }
        }

        private void linea(String linea) throws IOException {

            if (linea.isEmpty()) {
                return;
            }

            if (linea.startsWith("\"")) {
                avisos.append(new Json(linea).comoTexto()).append('\n');
            } else if (columnas == null) {
                encabezar(Postgres.columnas(linea));
            } else {
                fila(new Json(linea).elementos().stream().map(Json::comoTexto).toList());
            }
        }

        private void encabezar(List<Columna> nuevas) throws IOException {
            columnas = nuevas;
            if (conColumnas) {
                enviarColumnas(nuevas, formatos);
            }
        }

        private void fila(List<String> valores) throws IOException {

            Mensaje mensaje = new Mensaje().corto(valores.size());

            for (int k = 0; k < valores.size(); k++) {
                mensaje.valor(valores.get(k) == null ? null
                        : formato(formatos, k) == 1 ? binario(valores.get(k), columnas.get(k).tipo())
                        : comoPostgres(valores.get(k), columnas.get(k).tipo()).getBytes(StandardCharsets.UTF_8));
            }

            enviar('D', mensaje);
            filas++;
        }

        void terminar(String primera, String segunda) throws IOException {

            if (primera.equals("EXPLAIN")) {
                encabezar(List.of(new Columna("QUERY PLAN", "TEXT")));
                for (String linea : avisos.toString().split("\n")) {
                    fila(List.of(linea));
                }
            }

            if (columnas == null && conColumnas && !simple) {
                enviar('n');
            }

            Matcher cantidad = CANTIDAD.matcher(avisos);
            String que = primera;

            if (cantidad.lookingAt()) {
                que = switch (cantidad.group(1)) {
                    case "insertados" -> "INSERT";
                    case "actualizados" -> "UPDATE";
                    default -> "DELETE";
                };
                filas = Long.parseLong(cantidad.group(2));
            } else if (avisos.toString().startsWith("Registro insertado")) {
                que = "INSERT";
                filas = 1;
            }

            enviar('C', new Mensaje().texto(switch (que) {
                case "INSERT" -> "INSERT 0 " + filas;
                case "UPDATE", "DELETE" -> que + " " + filas;
                case "CREATE", "DROP", "ALTER" -> que + " " + segunda;
                default -> columnas == null || que.equals("SHOW") ? que : "SELECT " + filas;
            }));
        }
    }

    // =====================================
    // VALORES
    // =====================================

    private static String comoPostgres(String valor, String tipo) {
        return tipo.equals("BOOL") ? valor.substring(0, 1) : valor;
    }

    private static byte[] binario(String texto, String tipo) {

        Object valor = Tipos.convertir(texto, tipo, ZoneOffset.UTC);

        return switch (valor) {
            case Integer v -> ByteBuffer.allocate(4).putInt(v).array();
            case Long v -> ByteBuffer.allocate(8).putLong(v).array();
            case Double v -> ByteBuffer.allocate(8).putDouble(v).array();
            case Boolean v -> new byte[]{(byte) (v ? 1 : 0)};
            case UUID v -> ByteBuffer.allocate(16).putLong(v.getMostSignificantBits()).putLong(v.getLeastSignificantBits()).array();
            case LocalDate v -> ByteBuffer.allocate(4).putInt((int) ChronoUnit.DAYS.between(EPOCA, v)).array();
            case LocalDateTime v -> microsegundos(v);
            case Instant v -> microsegundos(LocalDateTime.ofInstant(v, ZoneOffset.UTC));
            case BigDecimal v -> numerico(v);
            case Blob v -> v.getBytes();
            case Json v -> ("\1" + v.texto()).getBytes(StandardCharsets.UTF_8);
            default -> texto.getBytes(StandardCharsets.UTF_8);
        };
    }

    private static byte[] microsegundos(LocalDateTime valor) {
        return ByteBuffer.allocate(8).putLong(ChronoUnit.MICROS.between(EPOCA.atStartOfDay(), valor)).array();
    }

    private static final BigInteger GRUPO = BigInteger.valueOf(10_000);

    // Cifras de cuatro en cuatro: cuántas hay, el lugar de la primera, el signo y los decimales que se muestran
    private static byte[] numerico(BigDecimal valor) {

        int decimales = Math.max(0, valor.scale());
        int gruposDecimales = (decimales + 3) / 4;
        BigInteger resto = valor.setScale(gruposDecimales * 4, RoundingMode.UNNECESSARY).unscaledValue().abs();
        List<Short> grupos = new ArrayList<>();

        while (resto.signum() > 0) {
            BigInteger[] partes = resto.divideAndRemainder(GRUPO);
            grupos.add(0, partes[1].shortValue());
            resto = partes[0];
        }

        ByteBuffer salida = ByteBuffer.allocate(8 + grupos.size() * 2)
                .putShort((short) grupos.size()).putShort((short) (grupos.isEmpty() ? 0 : grupos.size() - 1 - gruposDecimales))
                .putShort((short) (valor.signum() < 0 ? 0x4000 : 0)).putShort((short) decimales);

        grupos.forEach(salida::putShort);

        return salida.array();
    }

    private static BigDecimal numero(ByteBuffer datos) {

        int cuantos = datos.getShort();
        int lugar = datos.getShort();
        int signo = datos.getShort() & 0xffff;
        int decimales = datos.getShort();

        if (signo != 0 && signo != 0x4000 || decimales < 0 || Math.abs(lugar) > 1000) {
            throw new Error("22003", "Número no admitido");
        }

        BigInteger valor = BigInteger.ZERO;

        for (int i = 0; i < cuantos; i++) {
            valor = valor.multiply(GRUPO).add(BigInteger.valueOf(datos.getShort()));
        }

        BigDecimal numero = new BigDecimal(valor, (cuantos - 1 - lugar) * 4).setScale(decimales, RoundingMode.HALF_UP);

        return signo == 0 ? numero : numero.negate();
    }

    // Los programas deciden por el código, no por el mensaje
    private static String codigo(RuntimeException e) {

        String mensaje = String.valueOf(e.getMessage());

        return e instanceof Error error ? error.codigo
                : e instanceof SecurityException ? "42501"
                : mensaje.startsWith("Error léxico") || mensaje.startsWith("Error sintáctico") ? "42601"
                : mensaje.startsWith("Valor repetido") ? "23505"
                : mensaje.contains("clave foránea de") ? "23503"
                : mensaje.contains("no admite NULL") ? "23502"
                : mensaje.startsWith("La fila no cumple el CHECK") ? "23514"
                : mensaje.matches("(?s)La tabla '.*' no existe.*") ? "42P01"
                : mensaje.matches("(?s)La tabla '.*' ya existe.*") ? "42P07"
                : mensaje.startsWith("No existe la columna") || mensaje.matches("(?s)La columna '.*' no existe.*") ? "42703"
                : mensaje.startsWith("No se puede convertir") ? "22P02"
                : mensaje.startsWith("División entre cero") ? "22012"
                : mensaje.startsWith("La fila está bloqueada") ? "55P03"
                : mensaje.startsWith("Dos transacciones se esperaban") ? "40P01"
                : mensaje.startsWith("La base está ocupada") ? "40001"
                : "XX000";
    }
}
