package com.gerasql.parser.app;

import com.gerasql.lexer.dto.Token;
import com.gerasql.parser.dto.Column;
import com.gerasql.parser.dto.Constraint;
import com.gerasql.parser.dto.Expression;
import com.gerasql.parser.dto.Order;
import com.gerasql.parser.dto.Privilege;
import com.gerasql.parser.dto.Routine;
import com.gerasql.parser.dto.SystemPrivilege;
import com.gerasql.storage.Tipos;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public class Parser {

    // Las expresiones se procesan con recursión: sin límite, una consulta podría agotar la pila
    private static final int MAX_OPERACIONES = 500;
    private static final int MAX_NIVELES = 100;

    // No pueden ser alias sin AS: "a LEFT JOIN b" se leería como un INNER JOIN con alias LEFT
    private static final Set<String> NO_ALIAS = Set.of(
            "INNER", "JOIN", "ON", "AS", "LEFT", "RIGHT", "FULL", "OUTER", "CROSS", "NATURAL",
            "USING", "GROUP", "HAVING", "LIMIT", "OFFSET", "UNION", "RETURNING", "FOR", "LATERAL"
    );

    // Lo que puede seguir a una columna llamada case
    private static final Set<String> NO_TRAS_CASE = Set.of(
            "AS", "IN", "LIKE", "BETWEEN", "COLLATE", "THEN", "ELSE", "END", "INNER", "JOIN", "LEFT", "RIGHT", "FULL",
            "GROUP", "HAVING", "LIMIT", "OFFSET", "UNION", "RETURNING"
    );

    public static final Set<String> AGREGADOS = Set.of("COUNT", "SUM", "AVG", "MIN", "MAX", "STRING_AGG");

    private final List<Token> tokens;
    // Las de los WITH que rodean a lo que se está leyendo
    private Map<String, Select.Derivada> conTablas = Map.of();

    private int posicion = 0;

    private int profundidad = 0;
    private int operaciones = 0;

    // Los valores de $1, $2...
    private final List<Expression.Literal> parametros;

    public Parser(List<Token> tokens) {
        this(tokens, List.of());
    }

    public Parser(List<Token> tokens, List<Expression.Literal> parametros) {
        this.tokens = tokens;
        this.parametros = parametros;
    }


    // =====================================
    // UTILIDADES
    // =====================================

    private Token peek() {
        return tokens.get(posicion);
    }


    private Token advance() {
        Token actual = peek();

        if (!actual.getTipo().equals("EOF")) {
            posicion++;
        }

        return actual;
    }


    private Token expect(String tipo) {

        Token actual = peek();

        if (!actual.getTipo().equals(tipo)) {
            throw error("Se esperaba " + tipo +
                    " pero se encontró " + actual.getTipo());
        }

        return advance();
    }


    private boolean avanzarSi(String tipo) {

        if (!peek().getTipo().equals(tipo)) {
            return false;
        }

        advance();
        return true;
    }


    // USER, TRIGGER, JOIN... no son palabras reservadas: siguen sirviendo como nombres de columna
    private static String palabra(Token token) {
        return token.getTipo().equals("IDENTIFIER")
                ? token.getValor().toUpperCase(Locale.ROOT)
                : token.getTipo();
    }


    private boolean esPalabra(String esperada) {
        return palabra(peek()).equals(esperada);
    }


    private boolean avanzarSiPalabra(String esperada) {

        if (!esPalabra(esperada)) {
            return false;
        }

        advance();
        return true;
    }


    private void expectPalabra(String esperada) {
        if (!avanzarSiPalabra(esperada)) {
            throw error("Se esperaba " + esperada + " pero se encontró " + palabra(peek()));
        }
    }


    private String identificador() {
        return expect("IDENTIFIER").getValor();
    }


    // tabla o esquema.tabla. PUBLIC es el de las tablas sin esquema
    private String nombreTabla() {

        String nombre = identificador();

        if (!avanzarSi("DOT")) {
            return nombre;
        }

        return nombre.equalsIgnoreCase("PUBLIC") ? identificador() : nombre + "." + identificador();
    }


    // Uno o más elementos separados por comas
    private <T> List<T> lista(Supplier<T> elemento) {

        List<T> elementos = new ArrayList<>();

        do {
            elementos.add(elemento.get());
        } while (avanzarSi("COMMA"));

        return elementos;
    }


    private IllegalArgumentException error(String mensaje) {
        return new IllegalArgumentException(
                "Error sintáctico: " + mensaje
        );
    }


    // =====================================
    // INSTRUCCIONES
    // =====================================

    // Solo una expresión: la de un DEFAULT
    public Expression parseDefault() {
        Expression expresion = parseSuma();
        expect("EOF");
        return expresion;
    }

    // La condición de un CHECK
    public Expression parseCheck() {
        Expression expresion = parseExpresion();
        expect("EOF");
        return expresion;
    }

    public Statement parse() {

        Statement resultado = switch (palabra(peek())) {
            case "CREATE" -> parseCreate();
            case "DROP" -> parseDrop();
            case "ALTER" -> palabra(tokens.get(posicion + 1)).equals("TABLE") ? parseAlterTable()
                    : palabra(tokens.get(posicion + 1)).equals("SEQUENCE") ? parseAlterSequence() : parseAlterUser();
            case "GRANT", "REVOKE" -> parseGrant();
            case "DO" -> {
                advance();
                yield new Bloque(parseCuerpo());
            }
            case "DECLARE" -> parseBloqueConVariables();
            case "EXPORT" -> {
                advance();
                expectPalabra("DATABASE");
                yield new Export();
            }
            case "SHOW" -> {
                advance();
                String que = palabra(advance());
                yield switch (que) {
                    case "COLUMNS", "INDEXES", "SEQUENCES", "CHECKS" -> new Show(que);
                    case "FOREIGN" -> {
                        expectPalabra("KEYS");
                        yield new Show("FOREIGN KEYS");
                    }
                    default -> throw error("Se esperaba COLUMNS, INDEXES, FOREIGN KEYS, CHECKS o SEQUENCES");
                };
            }
            case "BEGIN", "COMMIT", "ROLLBACK" -> new Transaction(Transaction.Tipo.valueOf(palabra(advance())));
            default -> parseDatos();
        };

        if (resultado instanceof Select select && select.espera() != null) {
            resultado = new SelectParaCambiar(select);
        }

        avanzarSi("SEMICOLON");
        expect("EOF");

        return resultado;
    }


    // Las que también se pueden usar dentro de un programa
    private Statement parseDatos() {
        return switch (palabra(peek())) {
            case "SELECT", "LPAREN" -> parseSelect();
            case "WITH" -> {
                Map<String, Select.Derivada> anteriores = conTablas;
                try {
                    parseWith();
                    yield parseDatos();
                } finally {
                    conTablas = anteriores;
                }
            }
            case "EXPLAIN" -> {
                advance();
                yield new Explain(parseSelect());
            }
            case "SET" -> {
                advance();
                expectPalabra("TIME");
                expectPalabra("ZONE");
                yield new SetZona(expect("STRING").getValor());
            }
            case "INSERT" -> parseInsert();
            case "UPDATE" -> parseUpdate();
            case "DELETE" -> parseDelete();
            case "CALL" -> parseCall();
            default -> throw error("Instrucción SQL no reconocida: " + palabra(peek()));
        };
    }


    private Statement parseCreate() {

        expect("CREATE");

        boolean reemplazar = avanzarSi("OR");

        if (reemplazar) {
            expectPalabra("REPLACE");
        }

        return switch (palabra(peek())) {
            case "FUNCTION", "PROCEDURE" -> new CreateObject.CreateRoutine(reemplazar, parseRutina(null));
            case "PACKAGE" -> parseCreatePackage(reemplazar);
            case "TRIGGER" -> parseCreateTrigger(reemplazar);
            default -> {

                if (reemplazar) {
                    throw error("OR REPLACE solo se puede usar con FUNCTION, PROCEDURE, PACKAGE o TRIGGER");
                }

                yield switch (palabra(peek())) {
                    case "USER" -> parseCreateUser();
                    case "SCHEMA" -> {
                        advance();
                        yield new CreateSchema(identificador(), avanzarSiPalabra("AUTHORIZATION") ? identificador() : null);
                    }
                    case "SEQUENCE" -> {
                        advance();
                        String nombre = identificador();
                        long inicio = avanzarSiPalabra("START") ? parseInicio() : 1;
                        long incremento = 1;

                        if (avanzarSiPalabra("INCREMENT")) {
                            expectPalabra("BY");
                            incremento = parseInicio();
                        }

                        if (incremento < 1 || incremento > Integer.MAX_VALUE) {
                            throw error("INCREMENT BY debe ser un INT mayor que cero");
                        }

                        yield new Secuencia(true, nombre, inicio, (int) incremento);
                    }
                    case "INDEX", "UNIQUE" -> parseCreateIndex();
                    case "JOB" -> parseCreateJob();
                    default -> parseCreateTable();
                };
            }
        };
    }


    private Statement parseDrop() {

        expectPalabra("DROP");

        String tipo = palabra(advance());

        return switch (tipo) {
            case "USER" -> new DropUser(identificador());
            case "TABLE", "SEQUENCE" -> {
                boolean siExiste = esPalabra("IF") && palabra(tokens.get(posicion + 1)).equals("EXISTS");
                if (siExiste) {
                    advance();
                    advance();
                }
                yield new DropObject(tipo, nombreTabla(), siExiste,
                        tipo.equals("TABLE") && avanzarSiPalabra("CASCADE"));
            }
            case "SCHEMA", "INDEX", "JOB", "FUNCTION", "PROCEDURE", "PACKAGE", "TRIGGER" ->
                    new DropObject(tipo, identificador());
            default -> throw error("No se puede eliminar: " + tipo);
        };
    }


    private CreateUser parseCreateUser() {

        expectPalabra("USER");

        String nombre = identificador();

        expectPalabra("PASSWORD");

        String password = expect("STRING").getValor();

        return new CreateUser(nombre, password, avanzarSiPalabra("ADMIN"));
    }


    private AlterUser parseAlterUser() {

        expectPalabra("ALTER");
        expectPalabra("USER");

        String nombre = identificador();

        expectPalabra("PASSWORD");

        String password = expect("STRING").getValor();

        return new AlterUser(nombre, password, avanzarSiPalabra("REPLACE") ? expect("STRING").getValor() : null);
    }


    private Statement parseGrant() {

        boolean conceder = palabra(advance()).equals("GRANT");

        if (esPalabra("CREATE")) {

            Set<SystemPrivilege> creacion = EnumSet.copyOf(lista(this::parsePrivilegioCreacion));

            expectPalabra(conceder ? "TO" : "FROM");

            return new GrantCreate(conceder, creacion, identificador());
        }

        Set<Privilege> privilegios = avanzarSiPalabra("EXECUTE") ? Set.of(Privilege.EXECUTE)
                : avanzarSiPalabra("ALL") ? Privilege.DE_TABLA
                : EnumSet.copyOf(lista(this::parsePrivilegio));

        expectPalabra("ON");

        String tableName = nombreTabla();

        expectPalabra(conceder ? "TO" : "FROM");

        return new Grant(conceder, privilegios, tableName, identificador());
    }


    private SystemPrivilege parsePrivilegioCreacion() {

        expect("CREATE");

        String tipo = palabra(advance());

        return switch (tipo) {
            case "TABLE", "PROCEDURE", "TRIGGER", "JOB" -> SystemPrivilege.valueOf(tipo);
            default -> throw error("Usa CREATE TABLE, CREATE PROCEDURE, CREATE TRIGGER o CREATE JOB");
        };
    }


    private Privilege parsePrivilegio() {

        String privilegio = palabra(advance());

        return switch (privilegio) {
            case "SELECT", "INSERT", "UPDATE", "DELETE", "REFERENCES" -> Privilege.valueOf(privilegio);
            default -> throw error("Privilegio no válido: " + privilegio);
        };
    }


    private boolean avanzarSiNoExiste() {

        if (!esPalabra("IF") || !tokens.get(posicion + 1).getTipo().equals("NOT")) {
            return false;
        }

        advance();
        advance();
        expectPalabra("EXISTS");

        return true;
    }


    private CreateTable parseCreateTable() {

        expect("TABLE");

        boolean siNoExiste = avanzarSiNoExiste();
        String tableName = nombreTabla();
        List<Column> columnas = new ArrayList<>();
        List<String> noNulas = new ArrayList<>();
        List<Constraint> restricciones = new ArrayList<>();

        expect("LPAREN");

        do {

            Constraint restriccion = parseRestriccion();

            if (restriccion != null) {
                restricciones.add(restriccion);
                continue;
            }

            columnas.add(parseDefinicion(tableName, noNulas, restricciones));

        } while (avanzarSi("COMMA"));

        expect("RPAREN");

        if (restricciones.stream().filter(r -> r instanceof Constraint.Index i && i.primario()).count() > 1) {
            throw error("Una tabla solo puede tener una PRIMARY KEY");
        }

        return new CreateTable(tableName, siNoExiste, columnas, noNulas, restricciones);
    }


    // Una columna con su tipo y sus opciones
    private Column parseDefinicion(String tableName, List<String> noNulas, List<Constraint> restricciones) {

        String nombre = identificador();
        String serial = avanzarSiPalabra("SERIAL") ? "INT" : avanzarSiPalabra("BIGSERIAL") ? "BIGINT" : null;
        String tipo = serial == null ? parseTipo() : serial;
        String defecto = parseOpciones(nombre, noNulas, restricciones);

        if (serial == null) {
            return new Column(nombre, tipo, defecto);
        }

        if (defecto != null) {
            throw error("Una columna SERIAL no admite DEFAULT");
        }

        noNulas.add(nombre);

        return Column.serial(tableName, nombre, tipo);
    }


    // Lo que puede seguir al tipo de una columna, en cualquier orden. Devuelve su DEFAULT
    private String parseOpciones(String columna, List<String> noNulas, List<Constraint> restricciones) {

        String defecto = null;

        while (true) {

            if (avanzarSiPalabra("DEFAULT")) {
                defecto = parseDefecto();
            } else if (avanzarSi("NOT")) {
                expect("NULL");
                noNulas.add(columna);
            } else if (avanzarSiPalabra("PRIMARY")) {
                expectPalabra("KEY");
                restricciones.add(new Constraint.Index(null, true, true, List.of(columna)));
            } else if (avanzarSiPalabra("UNIQUE")) {
                restricciones.add(new Constraint.Index(null, true, false, List.of(columna)));
            } else if (esPalabra("REFERENCES")) {
                restricciones.add(parseReferencia(List.of(columna)));
            } else if (avanzarSiPalabra("CHECK")) {
                restricciones.add(parseCondicion(null));
            } else {
                return defecto;
            }
        }
    }


    private Constraint.Check parseCondicion(String nombre) {

        expect("LPAREN");

        int desde = posicion;

        parseExpresion();

        String condicion = textoDesde(desde);

        expect("RPAREN");

        return new Constraint.Check(nombre, condicion);
    }


    // PRIMARY KEY (...), FOREIGN KEY (...) o [CONSTRAINT nombre] CHECK (...).
    // Devuelve null si es otra cosa: "primary INT" es una columna
    private Constraint parseRestriccion() {

        if (esPalabra("CHECK") && tokens.get(posicion + 1).getTipo().equals("LPAREN")) {
            advance();
            return parseCondicion(null);
        }

        if (esPalabra("CONSTRAINT") && palabra(tokens.get(Math.min(posicion + 2, tokens.size() - 1))).equals("CHECK")) {
            advance();
            String nombre = identificador();
            advance();
            return parseCondicion(nombre);
        }

        if (!palabra(tokens.get(Math.min(posicion + 1, tokens.size() - 1))).equals("KEY")) {
            return null;
        }

        if (avanzarSiPalabra("PRIMARY")) {
            advance();
            return new Constraint.Index(null, true, true, parseColumnas());
        }

        if (avanzarSiPalabra("FOREIGN")) {
            advance();
            return parseReferencia(parseColumnas());
        }

        return null;
    }


    private Constraint parseReferencia(List<String> columnas) {

        expectPalabra("REFERENCES");

        String tabla = nombreTabla();
        List<String> referencias = parseColumnas();
        boolean cascada = avanzarSiPalabra("ON");

        if (cascada) {
            expect("DELETE");
            expectPalabra("CASCADE");
        }

        return new Constraint.ForeignKey(columnas, tabla, referencias, cascada);
    }


    private List<String> parseColumnas() {

        expect("LPAREN");
        List<String> columnas = lista(this::identificador);
        expect("RPAREN");

        return columnas;
    }


    private Statement parseAlterTable() {

        expectPalabra("ALTER");
        expect("TABLE");

        String tableName = nombreTabla();

        if (avanzarSiPalabra("ALTER")) {

            avanzarSiPalabra("COLUMN");

            String columna = identificador();

            if (avanzarSiPalabra("TYPE")) {
                return new AlterTable(tableName, new Constraint.Tipo(columna, parseTipo()));
            }

            boolean activar = avanzarSiPalabra("SET");

            if (!activar) {
                expectPalabra("DROP");
            }

            if (activar && avanzarSiPalabra("DATA")) {
                expectPalabra("TYPE");
                return new AlterTable(tableName, new Constraint.Tipo(columna, parseTipo()));
            }

            if (avanzarSiPalabra("DEFAULT")) {
                return new AlterTable(tableName, new Constraint.Defecto(columna, activar ? parseDefecto() : null));
            }

            expect("NOT");
            expect("NULL");

            return new AlterTable(tableName, new Constraint.NoNula(columna, activar));
        }

        if (avanzarSiPalabra("RENAME")) {

            avanzarSiPalabra("COLUMN");

            String columna = identificador();
            expectPalabra("TO");

            return new AlterTable(tableName, new Constraint.Nombre(columna, identificador()));
        }

        if (avanzarSiPalabra("DROP")) {

            if (avanzarSiPalabra("CONSTRAINT")) {
                return new AlterTable(tableName, new Constraint.QuitarCheck(identificador()));
            }

            avanzarSiPalabra("COLUMN");

            boolean siExiste = avanzarSiPalabra("IF");

            if (siExiste) {
                expectPalabra("EXISTS");
            }

            return new QuitarColumna(tableName, siExiste, identificador());
        }

        expectPalabra("ADD");

        Constraint restriccion = parseRestriccion();

        if (restriccion != null) {
            return new AlterTable(tableName, restriccion);
        }

        avanzarSiPalabra("COLUMN");

        boolean siNoExiste = avanzarSiNoExiste();

        List<String> noNulas = new ArrayList<>();
        List<Constraint> restricciones = new ArrayList<>();

        return new AgregarColumna(
                tableName, siNoExiste, parseDefinicion(tableName, noNulas, restricciones), noNulas, restricciones);
    }


    private Secuencia parseAlterSequence() {

        expectPalabra("ALTER");
        expectPalabra("SEQUENCE");

        String nombre = nombreTabla();

        expectPalabra("RESTART");

        return new Secuencia(false, nombre, parseInicio(), 1);
    }


    // [WITH] número
    private long parseInicio() {

        avanzarSiPalabra("WITH");

        Object inicio = numero(expect("NUMBER").getValor());

        if (!(inicio instanceof Integer) && !(inicio instanceof Long)) {
            throw error("El inicio de una secuencia debe ser un BIGINT");
        }

        return ((Number) inicio).longValue();
    }


    // Se guarda como texto. Sin comparaciones: el NOT que sigue es de NOT NULL
    private String parseDefecto() {

        int desde = posicion;

        parseSuma();

        return textoDesde(desde);
    }


    private String textoDesde(int desde) {
        return tokens.subList(desde, posicion).stream()
                .map(t -> t.getTipo().equals("STRING") ? "'" + t.getValor().replace("'", "''") + "'" : t.getValor())
                .collect(Collectors.joining(" "));
    }


    private AlterTable parseCreateIndex() {

        boolean unico = avanzarSiPalabra("UNIQUE");

        expectPalabra("INDEX");

        String nombre = identificador();

        expectPalabra("ON");

        String tableName = nombreTabla();

        // (datos ->> 'email') y no (a, b)
        if (!Set.of("COMMA", "RPAREN").contains(tokens.get(posicion + 2).getTipo())) {

            expect("LPAREN");
            Expression ruta = parseSuma();
            expect("RPAREN");

            return new AlterTable(tableName, new Constraint.Index(nombre, unico, false, List.of(), ruta));
        }

        return new AlterTable(tableName, new Constraint.Index(nombre, unico, false, parseColumnas()));
    }


    private CreateJob parseCreateJob() {

        expectPalabra("JOB");

        String nombre = identificador();

        expectPalabra("SCHEDULE");

        String cron = expect("STRING").getValor();

        expectPalabra("AS");

        return new CreateJob(nombre, cron, parseDatos());
    }


    private Column parseColumna() {
        return new Column(identificador(), parseTipo());
    }


    private String parseTipo() {

        Token tipo = advance();

        String nombre = Tipos.porNombre(palabra(tipo));

        if (nombre == null) {
            throw error("Tipo de dato no válido: " + tipo.getValor());
        }

        if (nombre.equals("TIMESTAMP") && avanzarSiPalabra("WITH")) {
            expectPalabra("TIME");
            expectPalabra("ZONE");
            return "TIMESTAMPTZ";
        }

        if (palabra(tipo).equals("DOUBLE")) {
            avanzarSiPalabra("PRECISION");
        }

        if (palabra(tipo).equals("VARCHAR") && avanzarSi("LPAREN")) {

            Object maximo = numero(expect("NUMBER").getValor());
            expect("RPAREN");

            if (!(maximo instanceof Integer n && n >= 1)) {
                throw error("VARCHAR necesita un máximo de caracteres, desde 1");
            }

            return "VARCHAR(" + maximo + ")";
        }

        if (nombre.equals("DECIMAL") && avanzarSi("LPAREN")) {

            Object digitos = numero(expect("NUMBER").getValor());
            Object decimales = avanzarSi("COMMA") ? numero(expect("NUMBER").getValor()) : (Object) 0;
            expect("RPAREN");

            if (!(digitos instanceof Integer p && decimales instanceof Integer s
                    && p >= 1 && p <= Tipos.MAX_DIGITOS && s <= p)) {
                throw error("DECIMAL admite de 1 a " + Tipos.MAX_DIGITOS + " dígitos, y no más decimales que dígitos");
            }

            return "DECIMAL(" + digitos + "," + decimales + ")";
        }

        return nombre;
    }


    private Insert parseInsert() {

        expect("INSERT");
        expect("INTO");

        String tableName = nombreTabla();
        List<String> columnas = peek().getTipo().equals("LPAREN") && !esSelectEntreParentesis()
                ? parseColumnas() : List.of();

        if (esSelect(posicion) || esSelectEntreParentesis()) {
            return new Insert(tableName, columnas, null, parseSelect(), parseConflicto(), parseReturning());
        }

        expect("VALUES");

        return new Insert(tableName, columnas, lista(this::parseFila), null, parseConflicto(), parseReturning());
    }


    private Insert.Conflicto parseConflicto() {

        if (!avanzarSiPalabra("ON")) {
            return null;
        }

        expectPalabra("CONFLICT");

        List<String> columnas = peek().getTipo().equals("LPAREN") ? parseColumnas() : List.of();

        expectPalabra("DO");

        if (avanzarSiPalabra("NOTHING")) {
            return new Insert.Conflicto(columnas, null, null);
        }

        if (columnas.isEmpty()) {
            throw error("ON CONFLICT DO UPDATE necesita las columnas de la clave: ON CONFLICT (id) DO UPDATE");
        }

        expect("UPDATE");

        return new Insert.Conflicto(columnas, parseAsignaciones(), parseWhere());
    }


    private List<Select.Columna> parseReturning() {

        if (!avanzarSiPalabra("RETURNING")) {
            return null;
        }

        return avanzarSi("STAR") ? List.of() : lista(this::parseColumnaSelect);
    }


    private List<Expression> parseFila() {

        expect("LPAREN");
        List<Expression> valores = lista(() -> esPalabra("DEFAULT")
                && Set.of("COMMA", "RPAREN").contains(tokens.get(posicion + 1).getTipo()) && avanzarSiPalabra("DEFAULT")
                ? Insert.POR_DEFECTO : parseExpresion());
        expect("RPAREN");

        return valores;
    }


    private boolean esSelectEntreParentesis() {
        return peek().getTipo().equals("LPAREN") && esSelect(posicion + 1);
    }


    // ((SELECT 1) UNION SELECT 2) es una consulta; ((SELECT 1) + 2), una cuenta
    private boolean esSelect(int inicio) {

        if (palabra(tokens.get(inicio)).equals("WITH")
                && tokens.get(inicio + 1).getTipo().equals("IDENTIFIER")) {
            return true;
        }

        int fin = inicio;

        while (tokens.get(fin).getTipo().equals("LPAREN")) {
            fin++;
        }

        if (fin == inicio || !tokens.get(fin).getTipo().equals("SELECT")) {
            return tokens.get(fin).getTipo().equals("SELECT");
        }

        int abiertos = fin - inicio;

        while (abiertos > 0 && fin < tokens.size() - 1) {
            fin++;
            String tipo = tokens.get(fin).getTipo();
            abiertos += tipo.equals("LPAREN") ? 1 : tipo.equals("RPAREN") ? -1 : 0;
        }

        return fin < tokens.size() - 1
                && Set.of("UNION", "ORDER", "LIMIT", "OFFSET").contains(palabra(tokens.get(fin + 1)));
    }


    // CASE y DISTINCT no son palabras reservadas: si detrás no empieza un valor, es una columna que se llama así
    private boolean sigueUnValor(Set<String> otras) {
        Token siguiente = tokens.get(posicion + 1);
        return Set.of("NUMBER", "DECIMAL", "FLOAT", "STRING", "PARAM", "NULL", "LPAREN", "MINUS", "NOT", "IDENTIFIER")
                .contains(siguiente.getTipo()) && !otras.contains(palabra(siguiente));
    }


    private boolean avanzarSiDistinct() {
        return esPalabra("DISTINCT") && (sigueUnValor(Set.of("AS", "IN", "LIKE", "BETWEEN"))
                || tokens.get(posicion + 1).getTipo().equals("STAR")) && avanzarSiPalabra("DISTINCT");
    }


    // WITH nombre (columnas) AS (SELECT ...), ... Las siguientes ven a las anteriores
    private void parseWith() {

        expectPalabra("WITH");

        boolean recursivas = avanzarSiPalabra("RECURSIVE");

        do {

            String nombre = identificador();
            List<String> columnas = peek().getTipo().equals("LPAREN") ? parseColumnas() : List.of();

            expectPalabra("AS");

            // PostgreSQL deja elegir si se calcula aparte: aquí siempre
            if (avanzarSi("NOT") | avanzarSiPalabra("MATERIALIZED")) {
                avanzarSiPalabra("MATERIALIZED");
            }

            Select.Derivada tabla = new Select.Derivada(nombre, columnas, false, true);
            Map<String, Select.Derivada> anteriores = conTablas;

            if (recursivas) {
                definir(tabla);
            }

            expect("LPAREN");

            if (!esSelect(posicion)) {
                throw error("WITH solo admite consultas");
            }

            tabla.select = anidado(this::parseSelect);
            expect("RPAREN");

            conTablas = anteriores;
            definir(tabla);

        } while (avanzarSi("COMMA"));
    }


    private void definir(Select.Derivada tabla) {
        Map<String, Select.Derivada> nuevas = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        nuevas.putAll(conTablas);
        nuevas.put(tabla.nombre, tabla);
        conTablas = nuevas;
    }


    private Select parseSelect() {

        Map<String, Select.Derivada> anteriores = conTablas;

        try {

            if (esPalabra("WITH")) {
                parseWith();
            }

            Select select = parseUnion();

            return esPalabra("FOR") && palabra(tokens.get(posicion + 1)).equals("UPDATE")
                    ? parseParaCambiar(select) : select;

        } finally {
            conTablas = anteriores;
        }
    }


    private Select parseParaCambiar(Select select) {

        advance();
        advance();

        if (select.tablas().isEmpty() || select.distinto() || !select.grupo().isEmpty() || select.having() != null
                || !select.uniones().isEmpty()) {
            throw error("FOR UPDATE necesita un SELECT de tablas, sin DISTINCT, GROUP BY ni UNION");
        }

        if (select.tablas().stream().anyMatch(t -> t.derivada() != null)) {
            throw error("FOR UPDATE solo admite tablas: ponlo dentro de la subconsulta");
        }

        Select.Espera espera = Select.Espera.ESPERAR;

        if (avanzarSiPalabra("NOWAIT")) {
            espera = Select.Espera.FALLAR;
        } else if (avanzarSiPalabra("SKIP")) {
            expectPalabra("LOCKED");
            espera = Select.Espera.SALTAR;
        }

        if (select.tablas().size() > 1 && espera != Select.Espera.ESPERAR) {
            throw error("SKIP LOCKED y NOWAIT solo admiten una tabla");
        }

        return select.con(espera);
    }


    private Select parseUnion() {

        boolean entreParentesis = peek().getTipo().equals("LPAREN");
        Select primero = parseOperando();
        List<Select.Union> uniones = new ArrayList<>(List.of(new Select.Union(true, primero)));
        List<Order> orden = List.of();

        while (avanzarSiPalabra("UNION")) {
            contar();
            uniones.add(new Select.Union(avanzarSiPalabra("ALL"), parseOperando()));
        }

        if (avanzarSi("ORDER")) {
            expect("BY");
            orden = lista(this::parseOrden);
        }

        Expression limite = avanzarSiPalabra("LIMIT") ? parseExpresion() : null;
        Expression desplazamiento = avanzarSiPalabra("OFFSET") ? parseExpresion() : null;

        if (uniones.size() == 1 && !entreParentesis) {
            return primero.con(orden, limite, desplazamiento);
        }

        if (uniones.size() == 1 && orden.isEmpty() && limite == null && desplazamiento == null) {
            return primero;
        }

        return new Select(false, List.of(), List.of(), null, List.of(), null, uniones, orden, limite, desplazamiento);
    }


    // Entre paréntesis puede llevar su propio ORDER BY, LIMIT y UNION
    private Select parseOperando() {

        if (!avanzarSi("LPAREN")) {
            return parseSelectSimple();
        }

        Select select = anidado(this::parseSelect);
        expect("RPAREN");

        return select;
    }


    // Hasta donde puede empezar un UNION
    private Select parseSelectSimple() {

        expect("SELECT");

        boolean distinto = avanzarSiDistinct();

        List<Select.Columna> columnas = avanzarSi("STAR") ? List.of() : lista(this::parseColumnaSelect);
        List<Select.Tabla> tablas = new ArrayList<>();

        if (avanzarSi("FROM")) {

            tablas.add(parseTabla(null, false, false));

            while (esPalabra("INNER") || esPalabra("JOIN") || esPalabra("LEFT")
                    || esPalabra("RIGHT") || esPalabra("FULL") || esPalabra("CROSS") || peek().getTipo().equals("COMMA")) {

                // FROM a, b y FROM a CROSS JOIN b juntan cada fila con todas
                if (avanzarSi("COMMA") || avanzarSiPalabra("CROSS")) {

                    if (!tokens.get(posicion - 1).getTipo().equals("COMMA")) {
                        expectPalabra("JOIN");
                    }

                    tablas.add(parseTabla(new Expression.Literal(true), false, false));
                    continue;
                }

                boolean completa = avanzarSiPalabra("FULL");
                boolean externa = completa || avanzarSiPalabra("LEFT");
                boolean conserva = completa || !externa && avanzarSiPalabra("RIGHT");

                if (!avanzarSiPalabra(externa || conserva ? "OUTER" : "INNER") && !esPalabra("JOIN")) {
                    throw error("Se esperaba JOIN pero se encontró " + palabra(peek()));
                }

                expectPalabra("JOIN");

                Select.Tabla tabla = parseTabla(null, externa, conserva);

                if (conserva && tabla.derivada() != null && tabla.derivada().lateral) {
                    throw error("LATERAL no se puede usar con RIGHT ni FULL JOIN");
                }

                expectPalabra("ON");

                tablas.add(new Select.Tabla(
                        tabla.nombre(), tabla.alias(), parseExpresion(), externa, conserva, tabla.derivada()));
            }

        } else if (columnas.isEmpty()) {
            throw error("SELECT * necesita FROM");
        }

        Expression where = parseWhere();
        List<Expression> grupo = List.of();

        if (avanzarSiPalabra("GROUP")) {

            expect("BY");
            grupo = lista(this::parseExpresion);

            if (grupo.stream().anyMatch(Expression.Literal.class::isInstance)) {
                throw error("GROUP BY necesita columnas o expresiones, no valores fijos");
            }
        }

        Expression having = avanzarSiPalabra("HAVING") ? parseExpresion() : null;

        return new Select(distinto, columnas, tablas, where, grupo, having, List.of(), List.of(), null, null);
    }


    // tabla, tabla de WITH o [LATERAL] (SELECT ...), con su alias
    private Select.Tabla parseTabla(Expression on, boolean externa, boolean conserva) {

        boolean lateral = esPalabra("LATERAL") && tokens.get(posicion + 1).getTipo().equals("LPAREN")
                && avanzarSiPalabra("LATERAL");

        if (lateral || esSelectEntreParentesis()) {

            contar();
            expect("LPAREN");
            Select select = anidado(this::parseSelect);
            expect("RPAREN");

            String alias = parseAlias();

            if (alias == null) {
                throw error("Una subconsulta en FROM necesita un nombre: FROM (SELECT ...) AS nombre");
            }

            List<String> columnas = peek().getTipo().equals("LPAREN") ? parseColumnas() : List.of();
            Select.Derivada derivada = new Select.Derivada(alias, columnas, lateral, false);
            derivada.select = select;

            return new Select.Tabla(alias, alias, on, externa, conserva, derivada);
        }

        String nombre = nombreTabla();
        Select.Derivada derivada = conTablas.isEmpty() ? null : conTablas.get(nombre);

        // Aún no se terminó de leer: se usa a sí misma
        if (derivada != null && derivada.select == null) {
            derivada.recursiva = true;
        }

        return new Select.Tabla(nombre, parseAlias(), on, externa, conserva, derivada);
    }


    private Select.Columna parseColumnaSelect() {

        Expression expresion = parseExpresion();

        return new Select.Columna(expresion, avanzarSiPalabra("AS") ? identificador() : null);
    }


    private String parseAlias() {

        if (avanzarSiPalabra("AS")) {
            return identificador();
        }

        return peek().getTipo().equals("IDENTIFIER") && !NO_ALIAS.contains(palabra(peek()))
                ? identificador()
                : null;
    }


    private Order parseOrden() {

        Expression expresion = parseExpresion();

        if (expresion instanceof Expression.Literal) {
            throw error("ORDER BY necesita una columna o una expresión, no un valor fijo");
        }

        if (avanzarSiPalabra("COLLATE")) {
            expresion = new Expression.Llamada(
                    "ORDER COLLATE", List.of(expresion, new Expression.Literal(expect("STRING").getValor()))
            );
        }

        boolean descendente = avanzarSi("DESC");

        if (!descendente) {
            avanzarSi("ASC");
        }

        return new Order(expresion, descendente);
    }


    private Update parseUpdate() {

        expect("UPDATE");

        String tableName = nombreTabla();

        return new Update(tableName, parseAsignaciones(), parseWhere(), parseReturning());
    }


    private Map<String, Expression> parseAsignaciones() {

        expect("SET");

        Map<String, Expression> asignaciones = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        do {

            String columna = identificador();

            expect("EQUALS");

            if (asignaciones.put(columna, parseExpresion()) != null) {
                throw error("Columna repetida en SET: " + columna);
            }

        } while (avanzarSi("COMMA"));

        return asignaciones;
    }


    private Delete parseDelete() {

        expect("DELETE");
        expect("FROM");

        String tableName = nombreTabla();

        return new Delete(tableName, parseWhere(), parseReturning());
    }


    // Devuelve null si no hay WHERE
    private Expression parseWhere() {
        return avanzarSi("WHERE") ? parseExpresion() : null;
    }


    private Call parseCall() {

        expectPalabra("CALL");

        String nombre = identificador();

        if (avanzarSi("DOT")) {
            nombre += "." + identificador();
        }

        return new Call(nombre, parseArgumentos());
    }


    private List<Expression> parseArgumentos() {

        expect("LPAREN");

        List<Expression> argumentos = peek().getTipo().equals("RPAREN")
                ? List.of()
                : lista(this::parseExpresion);

        expect("RPAREN");

        return argumentos;
    }


    // =====================================
    // PROGRAMAS
    // =====================================

    private Routine parseRutina(String paquete) {

        boolean funcion = palabra(peek()).equals("FUNCTION");

        if (!funcion && !esPalabra("PROCEDURE")) {
            throw error("Se esperaba FUNCTION o PROCEDURE pero se encontró " + palabra(peek()));
        }

        advance();

        String nombre = identificador();

        Set<String> deSalida = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

        expect("LPAREN");
        List<Column> parametros = peek().getTipo().equals("RPAREN")
                ? List.of()
                : lista(() -> parseParametro(deSalida));
        expect("RPAREN");

        if (funcion && !deSalida.isEmpty()) {
            throw error("Una función no puede tener parámetros OUT");
        }

        String tipoRetorno = null;

        if (funcion) {
            expectPalabra("RETURNS");
            tipoRetorno = parseTipo();
        }

        avanzarSiPalabra("AS");

        return new Routine(paquete, nombre, parametros, deSalida, tipoRetorno, parseCuerpo());
    }


    private Column parseParametro(Set<String> deSalida) {

        // "out INT" es un parámetro normal que se llama out
        boolean salida = esPalabra("OUT") && tokens.get(posicion + 1).getTipo().equals("IDENTIFIER")
                && !Set.of("COMMA", "RPAREN").contains(tokens.get(posicion + 2).getTipo());

        if (salida) {
            advance();
        }

        Column parametro = parseColumna();

        if (salida) {
            deSalida.add(parametro.getNombre());
        }

        return parametro;
    }


    private CreateObject parseCreatePackage(boolean reemplazar) {

        expectPalabra("PACKAGE");

        String nombre = identificador();

        expectPalabra("AS");

        List<Routine> rutinas = new ArrayList<>();

        do {
            rutinas.add(parseRutina(nombre));
            expect("SEMICOLON");
        } while (!esPalabra("END"));

        advance();

        return new CreateObject.CreatePackage(reemplazar, nombre, rutinas);
    }


    private CreateObject parseCreateTrigger(boolean reemplazar) {

        expectPalabra("TRIGGER");

        String nombre = identificador();
        boolean antes = avanzarSiPalabra("BEFORE");

        if (!antes) {
            expectPalabra("AFTER");
        }

        Privilege evento = parsePrivilegio();

        if (evento == Privilege.SELECT || evento == Privilege.REFERENCES) {
            throw error("Un trigger solo puede ser de INSERT, UPDATE o DELETE");
        }

        expectPalabra("ON");

        String tableName = nombreTabla();

        return new CreateObject.CreateTrigger(reemplazar, nombre, antes, evento, tableName, parseCuerpo());
    }


    private List<Statement> parseCuerpo() {

        expectPalabra("BEGIN");
        List<Statement> cuerpo = parseBloque();
        expectPalabra("END");

        return cuerpo;
    }


    // DECLARE x INT = 1; y TEXT; BEGIN ... END. DECLARE se puede repetir en cada variable
    private Bloque parseBloqueConVariables() {

        List<Statement> instrucciones = new ArrayList<>();

        do {
            instrucciones.add(anidado(this::parseDeclare));
            expect("SEMICOLON");
        } while (!esPalabra("BEGIN"));

        instrucciones.addAll(parseCuerpo());

        return new Bloque(instrucciones);
    }


    // Hasta END, ELSE o ELSEIF, sin consumirlo
    private List<Statement> parseBloque() {

        List<Statement> instrucciones = new ArrayList<>();

        while (!esPalabra("END") && !esPalabra("ELSE") && !esPalabra("ELSEIF")) {
            instrucciones.add(anidado(this::parseInstruccion));
            expect("SEMICOLON");
        }

        return instrucciones;
    }


    private Statement parseInstruccion() {

        // Cada instrucción tiene su propio límite de operaciones
        int externas = operaciones;
        operaciones = 0;

        try {
            return switch (palabra(peek())) {
                case "DECLARE" -> parseDeclare();
                case "SET" -> parseAssign();
                case "IF" -> parseIf();
                case "WHILE" -> parseWhile();
                case "FOR" -> parseFor();
                case "OPEN" -> {
                    advance();
                    yield new Control.Open(identificador());
                }
                case "FETCH" -> parseFetch();
                case "CLOSE" -> {
                    advance();
                    yield new Control.Close(identificador());
                }
                case "RETURN" -> {
                    advance();
                    yield new Control.Return(peek().getTipo().equals("SEMICOLON") ? null : parseExpresion());
                }
                case "RAISE" -> {
                    advance();
                    yield new Control.Raise(parseExpresion());
                }
                default -> {

                    Statement datos = parseDatos();

                    if (datos instanceof Modificacion cambio && cambio.getDevolver() != null) {
                        throw error("RETURNING no se puede usar dentro de un programa");
                    }

                    yield datos;
                }
            };
        } finally {
            operaciones = externas;
        }
    }


    private Statement parseDeclare() {

        avanzarSiPalabra("DECLARE");

        String nombre = identificador();

        if (avanzarSiPalabra("CURSOR")) {
            expectPalabra("FOR");
            return new Control.DeclareCursor(nombre, parseSelect());
        }

        String tipo = parseTipo();

        return new Control.Declare(nombre, tipo, avanzarSi("EQUALS") ? parseExpresion() : new Expression.Literal(null));
    }


    private Statement parseAssign() {

        advance();

        Expression.Nombre destino = parseNombre(identificador());

        expect("EQUALS");

        return new Control.Assign(destino, parseExpresion());
    }


    // Se llama con IF o ELSEIF en la posición actual
    private Statement parseIf() {

        advance();

        Expression condicion = parseExpresion();

        expectPalabra("THEN");

        List<Statement> si = parseBloque();

        if (esPalabra("ELSEIF")) {
            return new Control.If(condicion, si, List.of(anidado(this::parseIf)));
        }

        List<Statement> no = avanzarSiPalabra("ELSE") ? parseBloque() : List.of();

        expectPalabra("END");
        expectPalabra("IF");

        return new Control.If(condicion, si, no);
    }


    private Statement parseWhile() {

        advance();

        Expression condicion = parseExpresion();

        expectPalabra("DO");
        List<Statement> cuerpo = parseBloque();
        expectPalabra("END");
        expectPalabra("WHILE");

        return new Control.While(condicion, cuerpo);
    }


    private Statement parseFor() {

        advance();

        String nombre = identificador();

        expectPalabra("IN");

        Select select = null;
        Expression desde = null;
        Expression hasta = null;

        if (esSelectEntreParentesis()) {
            advance();
            select = parseSelect();
            expect("RPAREN");
        } else {
            desde = parseSuma();
            expect("DOT");
            expect("DOT");
            hasta = parseSuma();
        }

        expectPalabra("DO");
        List<Statement> cuerpo = parseBloque();
        expectPalabra("END");
        expectPalabra("FOR");

        return select != null
                ? new Control.For(nombre, select, cuerpo)
                : new Control.ForRango(nombre, desde, hasta, cuerpo);
    }


    private Statement parseFetch() {

        advance();

        String cursor = identificador();

        expect("INTO");

        return new Control.Fetch(cursor, lista(() -> parseNombre(identificador())));
    }


    private <T> T anidado(Supplier<T> interior) {

        if (++profundidad > MAX_NIVELES) {
            throw error("Hay más de " + MAX_NIVELES + " niveles anidados");
        }

        T resultado = interior.get();
        profundidad--;

        return resultado;
    }


    // =====================================
    // EXPRESIONES, de menor a mayor precedencia
    // =====================================

    private Expression parseExpresion() {

        Expression expresion = parseAnd();

        while (avanzarSi("OR")) {
            expresion = binaria("OR", expresion, parseAnd());
        }

        return expresion;
    }


    private Expression parseAnd() {

        Expression expresion = parseNot();

        while (avanzarSi("AND")) {
            expresion = binaria("AND", expresion, parseNot());
        }

        return expresion;
    }


    private Expression parseNot() {

        if (avanzarSi("NOT")) {
            contar();
            return new Expression.Negacion(anidado(this::parseNot));
        }

        return parseComparacion();
    }


    private Expression parseComparacion() {

        Expression izquierda = parseSuma();

        // IN, LIKE, ILIKE y BETWEEN no son palabras reservadas: el resto se compara por el tipo del token
        switch (esPalabra("IN") || esPalabra("LIKE") || esPalabra("ILIKE") || esPalabra("BETWEEN") ? "IN" : peek().getTipo()) {

            case "EQUALS", "OPERATOR" -> {
                String operador = advance().getValor();
                return binaria(operador.equals("<>") ? "!=" : operador, izquierda, parseSuma());
            }

            case "IS" -> {
                advance();
                boolean negado = avanzarSi("NOT");
                expect("NULL");
                return negar(negado, new Expression.EsNulo(izquierda));
            }

            case "NOT", "IN" -> {
                boolean negado = avanzarSi("NOT");

                boolean sinMayusculas = avanzarSiPalabra("ILIKE");

                if (sinMayusculas || avanzarSiPalabra("LIKE")) {
                    Expression patron = parseSuma();

                    if (sinMayusculas) {
                        izquierda = new Expression.Llamada("LOWER", List.of(izquierda));
                        patron = new Expression.Llamada("LOWER", List.of(patron));
                    }

                    if (avanzarSiPalabra("ESCAPE")) {
                        patron = new Expression.Llamada("LIKE ESCAPE", List.of(patron, parseSuma()));
                    }

                    return negar(negado, binaria("LIKE", izquierda, patron));
                }

                if (avanzarSiPalabra("BETWEEN")) {
                    return negar(negado, parseBetween(izquierda));
                }

                expectPalabra("IN");
                return negar(negado, parseIn(izquierda));
            }

            default -> {
                return izquierda;
            }
        }
    }


    private Expression parseBetween(Expression izquierda) {

        Expression desde = parseSuma();
        expect("AND");
        Expression hasta = parseSuma();

        // Como dos comparaciones puede usar un índice
        if (izquierda instanceof Expression.Nombre) {
            return binaria("AND", binaria(">=", izquierda, desde), binaria("<=", izquierda, hasta));
        }

        contar();
        return new Expression.Entre(izquierda, desde, hasta);
    }


    private Expression parseCase() {

        advance();
        contar();

        Expression operando = esPalabra("WHEN") ? null : parseExpresion();
        List<Expression.Caso.Rama> ramas = new ArrayList<>();

        do {
            expectPalabra("WHEN");
            contar();
            Expression cuando = parseExpresion();
            expectPalabra("THEN");
            ramas.add(new Expression.Caso.Rama(cuando, parseExpresion()));
        } while (esPalabra("WHEN"));

        Expression sino = avanzarSiPalabra("ELSE") ? parseExpresion() : new Expression.Literal(null);
        expectPalabra("END");

        return new Expression.Caso(operando, ramas, sino);
    }


    private Expression parseIn(Expression izquierda) {

        contar();
        expect("LPAREN");

        Expression resultado = esSelect(posicion)
                ? new Expression.EnSubconsulta(izquierda, anidado(this::parseSelect))
                : new Expression.EnLista(izquierda, anidado(() -> lista(this::parseExpresion)));

        expect("RPAREN");

        return resultado;
    }


    private static Expression negar(boolean negado, Expression expresion) {
        return negado ? new Expression.Negacion(expresion) : expresion;
    }


    private Expression parseSuma() {

        Expression expresion = parseProducto();

        while (peek().getTipo().equals("PLUS") || peek().getTipo().equals("MINUS")
                || peek().getTipo().equals("CONCAT")) {
            expresion = binaria(advance().getValor(), expresion, parseProducto());
        }

        return expresion;
    }


    private Expression parseProducto() {

        Expression expresion = parseUnario();

        while (peek().getTipo().equals("STAR") || peek().getTipo().equals("SLASH")) {
            expresion = binaria(advance().getValor(), expresion, parseUnario());
        }

        return expresion;
    }


    private Expression parseUnario() {

        if (!avanzarSi("MINUS")) {
            return parseSufijos(parsePrimario());
        }

        // El número se lee con su signo: -2147483648 es INT, 2147483648 no
        if (Set.of("NUMBER", "DECIMAL", "FLOAT").contains(peek().getTipo())) {
            return parseSufijos(new Expression.Literal(numero("-" + advance().getValor())));
        }

        contar();

        return new Expression.Binaria("-", new Expression.Literal(0), anidado(this::parseUnario));
    }


    // json -> 'campo', json ->> 0 y fecha AT TIME ZONE 'zona'
    private Expression parseSufijos(Expression expresion) {

        while (true) {

            if (peek().getTipo().equals("ARROW")) {

                String operador = advance().getValor();

                expresion = binaria(operador, expresion,
                        peek().getTipo().equals("MINUS") ? parseUnario() : parsePrimario());

            } else if (avanzarSi("CAST")) {

                contar();
                expresion = new Expression.Conversion(expresion, parseTipo());

            } else if (esPalabra("AT") && palabra(tokens.get(posicion + 1)).equals("TIME")) {

                advance();
                advance();
                expectPalabra("ZONE");
                contar();
                expresion = new Expression.Llamada("AT TIME ZONE", List.of(expresion, parsePrimario()));

            } else {
                return expresion;
            }
        }
    }


    // DATE '...', JSON '...' y, en hexadecimal, X'...'. null si no es un valor de esos
    private Expression parseValorConTipo() {

        if (!tokens.get(posicion + 1).getTipo().equals("STRING")) {
            return null;
        }

        String nombre = palabra(peek());
        String tipo = nombre.equals("X") ? "BLOB" : Tipos.porNombre(nombre);

        if (tipo == null) {
            return null;
        }

        advance();

        return new Expression.Conversion(
                new Expression.Literal((nombre.equals("X") ? "\\x" : "") + advance().getValor()), tipo
        );
    }


    private Expression parsePrimario() {

        switch (peek().getTipo()) {

            case "NUMBER", "DECIMAL", "FLOAT" -> {
                return new Expression.Literal(numero(advance().getValor()));
            }

            case "STRING" -> {
                return new Expression.Literal(advance().getValor());
            }

            case "PARAM" -> {
                String numero = advance().getValor();
                if (numero.length() > 5 || Integer.parseInt(numero) < 1 || Integer.parseInt(numero) > parametros.size()) {
                    throw error("Falta el valor de $" + numero);
                }
                return parametros.get(Integer.parseInt(numero) - 1);
            }

            case "NULL" -> {
                advance();
                return new Expression.Literal(null);
            }

            case "LPAREN" -> {

                advance();
                contar();

                Expression expresion = esSelect(posicion)
                        ? new Expression.Subconsulta(anidado(this::parseSelect))
                        : anidado(this::parseExpresion);

                expect("RPAREN");

                return expresion;
            }

            default -> {

                if (!peek().getTipo().equals("IDENTIFIER")) {
                    throw error("Se esperaba un valor pero se encontró " + peek().getTipo());
                }

                if (esPalabra("CASE") && sigueUnValor(NO_TRAS_CASE)) {
                    return anidado(this::parseCase);
                }

                Expression valor = parseValorConTipo();

                if (valor != null) {
                    return valor;
                }

                String nombre = identificador();
                boolean suelto = !peek().getTipo().equals("LPAREN") && !peek().getTipo().equals("DOT");

                if (suelto && (nombre.equalsIgnoreCase("TRUE") || nombre.equalsIgnoreCase("FALSE"))) {
                    return new Expression.Literal(Boolean.valueOf(nombre));
                }

                if (suelto && Set.of("CURRENT_DATE", "CURRENT_TIMESTAMP").contains(nombre.toUpperCase(Locale.ROOT))) {
                    return new Expression.Llamada(nombre, List.of());
                }

                if (nombre.equalsIgnoreCase("CAST") && peek().getTipo().equals("LPAREN")) {

                    advance();
                    contar();
                    Expression expresion = anidado(this::parseExpresion);
                    expectPalabra("AS");
                    String tipo = parseTipo();
                    expect("RPAREN");

                    return new Expression.Conversion(expresion, tipo);
                }

                if (nombre.equalsIgnoreCase("EXISTS") && peek().getTipo().equals("LPAREN")) {

                    advance();
                    contar();
                    Select select = anidado(this::parseSelect);
                    expect("RPAREN");

                    return new Expression.Existe(select);
                }

                Expression.Nombre referencia = parseNombre(nombre);

                if (!peek().getTipo().equals("LPAREN")) {
                    return referencia;
                }

                contar();

                if (referencia.calificador() == null && AGREGADOS.contains(nombre.toUpperCase(Locale.ROOT))) {
                    return parseVentana(parseAgregado(nombre.toUpperCase(Locale.ROOT)));
                }

                return parseVentana(new Expression.Llamada(
                        referencia.calificador() == null
                                ? referencia.nombre()
                                : referencia.calificador() + "." + referencia.nombre(),
                        anidado(this::parseArgumentos)
                ));
            }
        }
    }


    private Expression parseAgregado(String funcion) {

        expect("LPAREN");

        boolean distinto = avanzarSiDistinct();

        if (funcion.equals("STRING_AGG")) {

            Expression texto = anidado(this::parseExpresion);
            expect("COMMA");
            Expression separador = anidado(this::parseExpresion);
            List<Order> orden = parseOrdenes();
            expect("RPAREN");

            return new Expression.Agregado(funcion, distinto, texto, separador, orden);
        }

        Expression argumento = !distinto && funcion.equals("COUNT") && avanzarSi("STAR")
                ? null
                : anidado(this::parseExpresion);

        expect("RPAREN");

        return new Expression.Agregado(funcion, distinto, argumento);
    }


    private List<Order> parseOrdenes() {

        if (!avanzarSi("ORDER")) {
            return List.of();
        }

        expect("BY");
        return lista(this::parseOrden);
    }


    private Expression parseVentana(Expression funcion) {

        if (!esPalabra("OVER") || !tokens.get(posicion + 1).getTipo().equals("LPAREN")) {
            return funcion;
        }

        advance();
        advance();
        contar();

        List<Expression> particion = List.of();

        if (avanzarSiPalabra("PARTITION")) {
            expect("BY");
            particion = anidado(() -> lista(this::parseExpresion));
        }

        List<Order> orden = anidado(this::parseOrdenes);
        expect("RPAREN");

        return new Expression.Ventana(funcion, particion, orden);
    }


    private Expression.Nombre parseNombre(String primero) {

        // Dos puntos seguidos son los de FOR i IN a..b
        if (!peek().getTipo().equals("DOT") || tokens.get(posicion + 1).getTipo().equals("DOT")) {
            return new Expression.Nombre(null, primero);
        }

        advance();

        String segundo = identificador();

        // esquema.tabla.columna
        if (peek().getTipo().equals("DOT") && tokens.get(posicion + 1).getTipo().equals("IDENTIFIER")) {
            advance();
            String calificador = primero.equalsIgnoreCase("PUBLIC") ? segundo : primero + "." + segundo;
            return new Expression.Nombre(calificador, identificador());
        }

        return new Expression.Nombre(primero, segundo);
    }


    private Expression binaria(String operador, Expression izquierda, Expression derecha) {
        contar();
        return new Expression.Binaria(operador, izquierda, derecha);
    }


    private void contar() {
        if (++operaciones > MAX_OPERACIONES) {
            throw error("La instrucción supera las " + MAX_OPERACIONES + " operaciones y paréntesis");
        }
    }


    // INT o BIGINT si cabe; si no, DECIMAL, o FLOAT si lleva exponente
    private Object numero(String numero) {
        try {
            long entero = Long.parseLong(numero);
            return entero == (int) entero ? (Object) (int) entero : (Object) entero;
        } catch (NumberFormatException e) {
            return Tipos.convertir(numero, numero.toUpperCase(Locale.ROOT).contains("E") ? "FLOAT" : "DECIMAL", null);
        }
    }
}
