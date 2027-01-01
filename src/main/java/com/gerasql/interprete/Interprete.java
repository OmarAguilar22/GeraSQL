package com.gerasql.interprete;

import com.gerasql.catalog.Catalog;
import com.gerasql.catalog.Check;
import com.gerasql.catalog.ForeignKey;
import com.gerasql.catalog.Index;
import com.gerasql.catalog.TableSchema;
import com.gerasql.catalog.User;
import com.gerasql.lexer.app.Lexer;
import com.gerasql.parser.app.Bloque;
import com.gerasql.parser.app.Call;
import com.gerasql.parser.app.Control;
import com.gerasql.parser.app.CreateObject;
import com.gerasql.parser.app.Delete;
import com.gerasql.parser.app.Explain;
import com.gerasql.parser.app.Insert;
import com.gerasql.parser.app.Modificacion;
import com.gerasql.parser.app.Parser;
import com.gerasql.parser.app.Select;
import com.gerasql.parser.app.SelectParaCambiar;
import com.gerasql.parser.app.Show;
import com.gerasql.parser.app.Statement;
import com.gerasql.parser.app.Update;
import com.gerasql.parser.dto.Column;
import com.gerasql.parser.dto.Expression;
import com.gerasql.parser.dto.Order;
import com.gerasql.parser.dto.Privilege;
import com.gerasql.parser.dto.Routine;
import com.gerasql.storage.Json;
import com.gerasql.storage.QueryResult;
import com.gerasql.storage.Row;
import com.gerasql.storage.StorageEngine;
import com.gerasql.storage.Tipos;

import java.time.Duration;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

// Ejecuta consultas y programas. Comprueba los permisos en cada tabla que toca
public class Interprete {

    private static final int MAX_LLAMADAS = 100;
    private static final int MAX_TEXTO = 1_000_000;
    private static final int MAX_PATRON = 1000;
    private static final int TROZO = 32_000;
    private static final int MAX_JUNTO = 16 * 1024 * 1024;

    // Una consulta recursiva que no termina llenaría la memoria antes de agotar su tiempo
    private static final int MAX_RECURSIVAS = 1_000_000;

    // Resultado de resolver una expresión: su tipo (sin precisión, o null si es NULL) y cómo calcularla
    private record Compilada(String tipo, Supplier<Object> valor) {
    }

    // El resultado de una subconsulta que no depende de la fila de fuera: siempre es el mismo
    private interface Repetible extends Consumer<Predicate<Row>> {
    }

    // Lo que COUNT, SUM, AVG, MIN y MAX necesitan recordar de cada grupo
    private static class Estado {

        // Los valores ya contados; null sin DISTINCT
        private final Set<Object> vistos;

        private int cuenta;
        private long suma;

        // Lo mismo si son DECIMAL o FLOAT; null si no
        private Number sumaExacta;
        private Object menor;
        private Object mayor;

        private final List<Fragmento> fragmentos = new ArrayList<>();
        private final Comparator<List<Object>> orden;

        // orden solo lo usa STRING_AGG, y puede ser null
        Estado(boolean distinto, Comparator<List<Object>> orden) {
            this.orden = orden;
            vistos = distinto ? new HashSet<>() : null;
        }

        void agregar(Object recibido) {

            Object valor = recibido instanceof Fragmento f ? f.texto() : recibido;

            if (valor == null || vistos != null && !vistos.add(Tipos.llave(valor))) {
                return;
            }

            cuenta++;

            if (recibido instanceof Fragmento fragmento) {
                fragmentos.add(fragmento);
                return;
            }

            if (valor instanceof Integer numero) {
                suma += numero;
            } else if (valor instanceof Number otro) {
                // La suma de BIGINT es DECIMAL, para que quepa
                Number numero = otro instanceof Long n ? BigDecimal.valueOf(n) : otro;
                sumaExacta = sumaExacta == null ? numero : (Number) Tipos.operar("+", sumaExacta, numero);
            }

            menor = menor == null || Tipos.comparar(valor, menor) < 0 ? valor : menor;
            mayor = mayor == null || Tipos.comparar(valor, mayor) > 0 ? valor : mayor;
        }

        // Cada separador va delante de su texto, como en PostgreSQL
        private String juntar() {

            if (orden != null) {
                fragmentos.sort(Comparator.comparing(Fragmento::claves, orden));
            }

            StringBuilder texto = new StringBuilder(fragmentos.get(0).texto());

            for (Fragmento fragmento : fragmentos.subList(1, fragmentos.size())) {

                texto.append(fragmento.separador() == null ? "" : fragmento.separador()).append(fragmento.texto());

                if (texto.length() > MAX_JUNTO) {
                    throw new IllegalArgumentException("STRING_AGG supera los 16 MB");
                }
            }

            return texto.toString();
        }

        Object resultado(String funcion) {

            // Sin valores, todas menos COUNT devuelven NULL
            if (cuenta == 0 && !funcion.equals("COUNT")) {
                return null;
            }

            return switch (funcion) {
                case "COUNT" -> cuenta;
                case "MIN" -> menor;
                case "STRING_AGG" -> juntar();
                case "MAX" -> mayor;
                case "AVG" -> sumaExacta == null ? (int) (suma / cuenta) : Tipos.operar("/", sumaExacta, cuenta);
                default -> {

                    if (sumaExacta != null) {
                        yield sumaExacta;
                    }

                    if (suma != (int) suma) {
                        throw new IllegalArgumentException("SUM fuera de rango para INT: " + suma);
                    }
                    yield (int) suma;
                }
            };
        }
    }

    // Lo que STRING_AGG recibe de cada fila
    private record Fragmento(String texto, String separador, List<Object> claves) {
    }

    // Un COUNT, SUM... de la consulta. actual es el estado del grupo que se está calculando
    private static class Acumulador {

        private final boolean distinto;
        private final Supplier<Object> argumento;
        private final Comparator<List<Object>> orden;
        private Estado actual;

        Acumulador(boolean distinto, Supplier<Object> argumento, Comparator<List<Object>> orden) {
            this.distinto = distinto;
            this.argumento = argumento;
            this.orden = orden;
        }

        Estado nuevo() {
            return new Estado(distinto, orden);
        }
    }

    // Agrupación de la consulta cuyo ámbito es ambito
    private record Agrupacion(Ambito ambito, List<Expression> claves, List<Acumulador> acumuladores) {
    }

    // Una función con OVER. Se calcula cuando ya se conocen todas las filas
    private static class Ventana {

        private final List<Supplier<Object>> particion;
        private final List<Supplier<Object>> claves;
        private final Comparator<List<Object>> orden;
        private final List<Supplier<Object>> argumentos;
        private final BiConsumer<Ventana, List<Integer>> calculo;

        // De cada fila
        private final List<List<Object>> grupos = new ArrayList<>();
        private final List<List<Object>> ordenes = new ArrayList<>();
        private final List<List<Object>> valores = new ArrayList<>();
        private Object[] resultados;

        // La fila que se está entregando
        private int actual;

        Ventana(
                List<Supplier<Object>> particion, List<Supplier<Object>> claves, Comparator<List<Object>> orden,
                List<Supplier<Object>> argumentos, BiConsumer<Ventana, List<Integer>> calculo
        ) {
            this.particion = particion;
            this.claves = claves;
            this.orden = orden;
            this.argumentos = argumentos;
            this.calculo = calculo;
        }

        void anotar() {
            List<Object> grupo = calcular(particion);
            grupo.replaceAll(Tipos::llave);
            grupos.add(grupo);
            ordenes.add(calcular(claves));
            valores.add(calcular(argumentos));
        }

        // Las que empatan en ORDER BY
        boolean empatan(int a, int b) {
            return orden.compare(ordenes.get(a), ordenes.get(b)) == 0;
        }

        void terminar() {

            resultados = new Object[grupos.size()];
            Map<List<Object>, List<Integer>> filas = new LinkedHashMap<>();

            for (int i = 0; i < grupos.size(); i++) {
                filas.computeIfAbsent(grupos.get(i), g -> new ArrayList<>()).add(i);
            }

            for (List<Integer> grupo : filas.values()) {
                grupo.sort(Comparator.comparing(ordenes::get, orden));
                calculo.accept(this, grupo);
            }

            // Por si la consulta se vuelve a ejecutar
            grupos.clear();
            ordenes.clear();
            valores.clear();
        }
    }

    // Las filas de una consulta con ventanas, para volver a ponerlas cuando estén calculadas
    private record Visitada(List<List<Object>> filas, List<Estado> estados) {
    }

    // NULL va primero en ASC y último en DESC
    private static Comparator<List<Object>> comparador(List<Order> orden) {

        Comparator<List<Object>> comparador = (a, b) -> 0;

        for (int k = 0; k < orden.size(); k++) {

            int indice = k;
            Comparator<List<Object>> columna = Comparator.comparing(
                    claves -> claves.get(indice), Comparator.nullsFirst(Tipos::comparar));

            comparador = comparador.thenComparing(orden.get(k).descendente() ? columna.reversed() : columna);
        }

        return comparador;
    }

    // Ordena si hace falta, salta las primeras filas y para al llegar al máximo
    private static class Entrega {

        private record Resultado(List<Object> claves, Row fila) {
        }

        private final Predicate<Row> destino;
        private final boolean ordenar;
        private final int saltar;
        private final int maximo;
        private final Comparator<Resultado> comparador;
        private final List<Resultado> resultados = new ArrayList<>();
        private long vistas;

        // Con orden vacío, las filas salen como llegan
        Entrega(Predicate<Row> destino, List<Order> orden, int saltar, int maximo) {

            this.destino = destino;
            this.saltar = saltar;
            this.maximo = maximo;
            ordenar = !orden.isEmpty();

            this.comparador = Comparator.comparing(Resultado::claves, comparador(orden));
        }

        // false si ya no hacen falta más
        boolean agregar(Row fila, List<Supplier<Object>> claves) {

            if (!ordenar) {
                return entregar(fila);
            }

            resultados.add(new Resultado(calcular(claves), fila));

            // Con LIMIT no hace falta guardar las que seguro que no saldrán
            long necesarias = (long) saltar + maximo;

            if (resultados.size() > 2 * necesarias + 1000) {
                resultados.sort(comparador);
                resultados.subList((int) necesarias, resultados.size()).clear();
            }

            return true;
        }

        void terminar() {

            resultados.sort(comparador);

            for (Resultado resultado : resultados) {
                if (!entregar(resultado.fila())) {
                    return;
                }
            }
        }

        private boolean entregar(Row fila) {
            vistas++;
            return vistas <= saltar || destino.test(fila) && vistas - saltar < maximo;
        }
    }

    // Un RETURN ya ejecutado
    private record Retorno(Object valor) {
    }

    private final Catalog catalog;
    private final StorageEngine storage;
    private final Rutinas rutinas;
    private final Planificador planificador;

    // Con menos filas se tarda más en preparar la foto que en recorrer la tabla
    private static final int MIN_ADELANTO = 1000;

    private Adelanto adelanto;
    private IntPredicate cambiada;

    // Los de la sesión que ejecuta la instrucción; null si solo lee
    public interface Candados {

        // deLaTransaccion: se suelta al terminarla. esperar: si lo tiene otra sesión, espera en vez de devolver false
        boolean tomar(long clave, boolean deLaTransaccion, boolean esperar);

        boolean soltar(long clave);
    }

    private Candados candados;

    // null si se toman con el mismo catálogo
    private ToLongFunction<String> secuenciaAparte;

    // Zona horaria de la sesión y momento en que empezó la instrucción
    private ZoneId zona = ZoneId.systemDefault();
    private Instant ahora = Instant.now();

    // La consulta agrupada que se está compilando; null si no hay
    private Agrupacion agrupacion;

    // Las funciones con OVER de la consulta que se está compilando, null donde no se admiten
    private List<Ventana> ventanas;

    // Las tablas de WITH ya compiladas. null mientras se compila la parte no recursiva de la suya
    private Map<Select.Derivada, Consulta> vistas;

    // De las recursivas a medio calcular, las filas del paso anterior
    private final Map<Select.Derivada, List<Row>> pasos = new IdentityHashMap<>();

    // Tiempo máximo de cada instrucción en nanosegundos, 0 si no hay, y cuándo vence la actual
    private long limite;
    private long vencimiento;

    // Tablas con un INSERT, UPDATE o DELETE a medias: sus triggers no pueden modificarlas
    private final Set<String> enUso = new HashSet<>();

    public Interprete(Catalog catalog, StorageEngine storage, Rutinas rutinas) {
        this.catalog = catalog;
        this.storage = storage;
        this.rutinas = rutinas;
        planificador = new Planificador(storage);
    }

    public void setLimite(Duration limite) {
        this.limite = limite.toNanos();
    }

    // Se llama en cada vuelta de todo lo que puede tardar
    private void comprobarTiempo() {
        if (limite > 0 && System.nanoTime() - vencimiento > 0) {
            throw new IllegalArgumentException("La instrucción superó el tiempo máximo");
        }
    }

    // SELECT, EXPLAIN, SHOW COLUMNS, INSERT, UPDATE, DELETE o CALL. El resultado se entrega por partes
    // En una transacción, los números de una secuencia se toman fuera de ella: si no, dos que insertan en la misma
    // tabla tendrían que esperarse
    public void setCandados(Candados candados) {
        this.candados = candados;
    }

    public void setSecuenciaAparte(ToLongFunction<String> secuenciaAparte) {
        this.secuenciaAparte = secuenciaAparte;
    }

    private void empezar(ZoneId zona) {
        this.zona = zona;
        ahora = Instant.now().truncatedTo(ChronoUnit.MICROS);
        vencimiento = System.nanoTime() + limite;
        enUso.clear();
        agrupacion = null;
        ventanas = null;
        vistas = null;
        pasos.clear();
    }

    public void ejecutar(Statement stmt, User usuario, ZoneId zona, boolean json, Consumer<String> salida) {

        empezar(zona);

        Contexto contexto = new Contexto(List.of(usuario), false, 0, null, null, null);

        if (stmt instanceof SelectParaCambiar cambio) {
            mostrar(compilar(paraCambiar(cambio.select(), contexto), null, contexto), json, salida);
        } else if (stmt instanceof Select select) {
            mostrar(compilar(select, null, contexto), json, salida);
        } else if (stmt instanceof Modificacion cambio && cambio.getDevolver() != null) {
            mostrar(modificarYDevolver(cambio, contexto), json, salida);
        } else if (stmt instanceof Show show) {
            mostrar(switch (show.que()) {
                case "COLUMNS" -> columnasVisibles(usuario);
                case "INDEXES" -> indicesVisibles(usuario);
                case "FOREIGN KEYS" -> foraneasVisibles(usuario);
                case "CHECKS" -> checksVisibles(usuario);
                default -> secuenciasVisibles(usuario);
            }, json, salida);
        } else if (stmt instanceof Explain explain) {
            salida.accept(String.join("\n", compilar(explain.select(), null, contexto).plan()));
        } else {
            salida.accept(modificar(stmt, contexto));
        }
    }

    // Junta las filas en trozos: ni una a una, ni todas en memoria
    private void mostrar(Consulta consulta, boolean json, Consumer<String> salida) {

        StringBuilder trozo = new StringBuilder(
                json ? QueryResult.encabezadoJson(consulta.columnas()) : QueryResult.encabezado(consulta.columnas()));

        consulta.recorrido().accept(fila -> {

            trozo.append(json ? QueryResult.filaJson(fila, zona) : QueryResult.fila(fila, zona));

            if (trozo.length() > TROZO) {
                salida.accept(trozo.toString());
                trozo.setLength(0);
            }

            return true;
        });

        salida.accept(trozo.toString());
    }

    private String modificar(Statement stmt, Contexto contexto) {
        return switch (stmt) {

            case Insert insert -> {
                int filas = insertar(insert, contexto).size();
                yield insert.getSelect() == null && filas == 1 ? "Registro insertado en: " + insert.getTableName()
                        : "Registros insertados: " + filas;
            }

            case Update update -> "Registros actualizados: " + actualizar(update, contexto).size();

            case Delete delete -> "Registros eliminados: " + eliminar(delete, contexto).size();

            case Call call -> {
                List<String> salida = new ArrayList<>();
                llamar(call, new Contexto(contexto.usuarios(), false, 0, null, null, salida));
                salida.add("Procedimiento ejecutado: " + call.nombre());
                yield String.join("\n", salida);
            }

            case Bloque bloque -> {
                List<String> salida = new ArrayList<>();
                ejecutarBloque(bloque.cuerpo(), new Contexto(
                        contexto.usuarios(), false, 0, null, Ambito.dePrograma(), salida), false);
                salida.add("Bloque ejecutado");
                yield String.join("\n", salida);
            }

            default -> throw new IllegalArgumentException("Instrucción no soportada");
        };
    }

    // =====================================
    // PERMISOS
    // =====================================

    private TableSchema abrir(String tableName, Privilege privilegio, Contexto contexto) {

        if (privilegio != Privilege.SELECT) {

            if (contexto.soloLectura()) {
                throw new IllegalArgumentException("Una función no puede modificar datos");
            }

            Rutinas.impedirSistema(tableName);
        }

        TableSchema schema = catalog.existeTabla(tableName) ? catalog.buscarTabla(tableName) : null;

        for (User usuario : contexto.usuarios()) {
            if (!usuario.isAdmin() && (schema == null || !catalog.puede(usuario, privilegio, schema))) {
                throw new SecurityException(
                        usuario.getNombre() + " no tiene permiso de " + privilegio + " en " + tableName
                );
            }
        }

        if (schema == null) {
            schema = catalog.buscarTabla(tableName);
        }

        if (privilegio != Privilege.SELECT && enUso.contains(schema.getTableName())) {
            throw new IllegalArgumentException(
                    "Un trigger no puede modificar " + schema.getTableName() + " mientras se está modificando"
            );
        }

        return schema;
    }

    // =====================================
    // SELECT
    // =====================================

    private List<TableSchema> tablasVisibles(User usuario) {
        return catalog.getSchemas().values().stream()
                .filter(s -> !Rutinas.SISTEMA.contains(s.getTableName()))
                .filter(s -> usuario.isAdmin() || catalog.puede(usuario, Privilege.SELECT, s))
                .sorted(Comparator.comparing(TableSchema::getTableName)).toList();
    }

    // Una fila por columna de cada índice
    private Consulta indicesVisibles(User usuario) {

        List<Row> filas = new ArrayList<>();

        for (TableSchema tabla : tablasVisibles(usuario)) {
            for (Index indice : tabla.getIndices()) {
                for (int k = 0; k < indice.columnas().size(); k++) {
                    String columna = tabla.getColumnas().get(indice.columnas().get(k)).getNombre();
                    filas.add(new Row(List.of(tabla.getTableName(), indice.nombre(), indice.unico(), indice.primario(), k + 1,
                            indice.ruta() == null ? columna : indice.ruta().texto(columna))));
                }
            }
        }

        return new Consulta(List.of(new Column("tabla", "TEXT"), new Column("indice", "TEXT"), new Column("unico", "BOOL"),
                new Column("primario", "BOOL"), new Column("posicion", "INT"), new Column("columna", "TEXT")),
                destino -> filas.stream().allMatch(destino), List.of());
    }

    // Una fila por columna de cada clave foránea. numero las distingue dentro de su tabla
    private Consulta foraneasVisibles(User usuario) {

        List<Row> filas = new ArrayList<>();

        for (TableSchema tabla : tablasVisibles(usuario)) {
            for (int n = 0; n < tabla.getForaneas().size(); n++) {

                ForeignKey foranea = tabla.getForaneas().get(n);
                TableSchema otra = catalog.buscarTabla(foranea.tabla());

                for (int k = 0; k < foranea.columnas().size(); k++) {
                    filas.add(new Row(List.of(tabla.getTableName(), n + 1, k + 1,
                            tabla.getColumnas().get(foranea.columnas().get(k)).getNombre(), otra.getTableName(),
                            otra.getColumnas().get(foranea.referencias().get(k)).getNombre(), foranea.cascada())));
                }
            }
        }

        return new Consulta(List.of(new Column("tabla", "TEXT"), new Column("numero", "INT"), new Column("posicion", "INT"),
                new Column("columna", "TEXT"), new Column("otra_tabla", "TEXT"), new Column("otra_columna", "TEXT"),
                new Column("cascada", "BOOL")), destino -> filas.stream().allMatch(destino), List.of());
    }

    private Consulta checksVisibles(User usuario) {

        List<Row> filas = tablasVisibles(usuario).stream().flatMap(tabla -> tabla.getChecks().stream()
                .map(check -> new Row(List.of(tabla.getTableName(), check.nombre(), check.expresion())))).toList();

        return new Consulta(List.of(new Column("tabla", "TEXT"), new Column("nombre", "TEXT"), new Column("condicion", "TEXT")),
                destino -> filas.stream().allMatch(destino), List.of());
    }

    private Consulta secuenciasVisibles(User usuario) {

        Secuencias secuencias = new Secuencias(catalog, storage);
        Map<String, Long> incrementos = secuencias.incrementos();
        List<Row> filas = secuencias.todas().keySet().stream().filter(s -> usuario.esDueno(secuencias.duenoDe(s)))
                .map(s -> new Row(List.of(s, incrementos.getOrDefault(s, 1L).intValue()))).toList();

        return new Consulta(List.of(new Column("secuencia", "TEXT"), new Column("incremento", "INT")),
                destino -> filas.stream().allMatch(destino), List.of());
    }

    private Consulta columnasVisibles(User usuario) {

        List<Row> filas = new ArrayList<>();

        tablasVisibles(usuario).forEach(tabla -> {

                    List<Integer> primaria = tabla.getIndices().stream().filter(Index::primario)
                            .findFirst().map(Index::columnas).orElse(List.of());

                    for (int k = 0; k < tabla.getColumnas().size(); k++) {

                        Column columna = tabla.getColumnas().get(k);
                        int posicion = primaria.indexOf(k);

                        filas.add(new Row(Arrays.asList(tabla.getTableName(), columna.getNombre(), columna.getDeclaracion(),
                                !tabla.getNoNulas().contains(k) && posicion < 0, columna.getDefecto(),
                                posicion < 0 ? null : posicion + 1)));
                    }
                });

        return new Consulta(List.of(new Column("tabla", "TEXT"), new Column("columna", "TEXT"), new Column("tipo", "TEXT"),
                new Column("admite_null", "BOOL"), new Column("defecto", "TEXT"), new Column("clave_primaria", "INT")),
                destino -> filas.stream().allMatch(destino), List.of());
    }

    // Tablas de sistema por las que preguntan los programas hechos para PostgreSQL. null si no es una de ellas
    // Los nombres van en minúsculas, como allí los que se escriben sin comillas
    // shortcut: las PG_ están vacías, y quien mire en ellas creerá que no hay índices: rellenarlas si algún programa lo necesita
    private Consulta delSistema(String nombre, Contexto contexto) {

        String columnas = switch (nombre.toUpperCase(Locale.ROOT).replaceFirst("^PG_CATALOG\\.", "")) {
            case "INFORMATION_SCHEMA.TABLES" -> "table_schema,table_name,table_type";
            case "INFORMATION_SCHEMA.COLUMNS" -> "table_schema,table_name,column_name,data_type,is_nullable,column_default,ordinal_position";
            case "PG_TYPE" -> "typname,typtype,oid,typarray,typelem,typnamespace,typrelid,typbasetype";
            case "PG_CLASS" -> "relname,oid,relkind,relnamespace";
            case "PG_NAMESPACE" -> "nspname,oid";
            case "PG_RANGE" -> "rngtypid,rngsubtype";
            case "PG_ENUM" -> "enumlabel,enumtypid,enumsortorder,oid";
            default -> null;
        };

        if (columnas == null) {
            return null;
        }

        List<Row> filas = new ArrayList<>();
        boolean tablas = columnas.contains("table_type");

        if (columnas.startsWith("table_schema")) {
            tablasVisibles(contexto.usuarios().get(0)).forEach(tabla -> {

                int punto = tabla.getTableName().indexOf('.');
                String esquema = punto < 0 ? "public" : tabla.getTableName().substring(0, punto).toLowerCase(Locale.ROOT);
                String sola = tabla.getTableName().substring(punto + 1).toLowerCase(Locale.ROOT);

                if (tablas) {
                    filas.add(new Row(Arrays.asList(esquema, sola, "BASE TABLE")));
                    return;
                }

                for (int k = 0; k < tabla.getColumnas().size(); k++) {

                    Column columna = tabla.getColumnas().get(k);
                    int posicion = k;
                    boolean primaria = tabla.getIndices().stream().anyMatch(i -> i.primario() && i.columnas().contains(posicion));

                    filas.add(new Row(Arrays.asList(esquema, sola, columna.getNombre(), switch (columna.getTipo()) {
                        case "INT" -> "integer";
                        case "DECIMAL" -> "numeric";
                        case "FLOAT" -> "double precision";
                        case "BOOL" -> "boolean";
                        case "TIMESTAMP" -> "timestamp without time zone";
                        case "TIMESTAMPTZ" -> "timestamp with time zone";
                        case "JSON" -> "jsonb";
                        case "BLOB" -> "bytea";
                        default -> columna.getTipo().toLowerCase(Locale.ROOT);
                    }, primaria || tabla.getNoNulas().contains(k) ? "NO" : "YES", columna.getDefecto(), k + 1)));
                }
            });
        }

        return new Consulta(Arrays.stream(columnas.split(","))
                .map(c -> new Column(c, c.equals("ordinal_position") || c.contains("oid") ? "INT" : "TEXT")).toList(),
                destino -> filas.stream().allMatch(destino), List.of());
    }

    private String consultar(Select select, Contexto contexto) {
        StringBuilder texto = new StringBuilder();
        mostrar(compilar(select, contexto.ambito(), contexto), false, texto::append);
        return texto.toString();
    }

    private Consulta compilar(Select select, Ambito exterior, Contexto contexto) {

        Agrupacion externa = agrupacion;
        List<Ventana> deFuera = ventanas;
        boolean primera = vistas == null;

        agrupacion = null;
        ventanas = null;
        vistas = primera ? new IdentityHashMap<>() : vistas;

        try {
            return select.uniones().isEmpty()
                    ? compilarSelect(select, exterior, contexto) : compilarUnion(select, exterior, contexto);
        } finally {
            agrupacion = externa;
            ventanas = deFuera;
            vistas = primera ? null : vistas;
        }
    }

    private Consulta compilarUnion(Select select, Ambito exterior, Contexto contexto) {

        List<Select> selects = select.uniones().stream().map(Select.Union::select).toList();
        List<Consulta> partes = selects.stream().map(s -> compilar(s, exterior, contexto)).toList();
        List<String> explicacion = new ArrayList<>();
        partes.forEach(parte -> explicacion.addAll(parte.plan()));

        // UNION quita las repetidas de todo lo anterior; lo que se añada después con ALL se queda
        int sinRepetir = -1;

        for (int k = 0; k < select.uniones().size(); k++) {
            sinRepetir = select.uniones().get(k).todas() ? sinRepetir : k;
        }

        int ultima = sinRepetir;
        List<Column> columnas = new ArrayList<>();

        for (Consulta parte : partes) {
            if (parte.columnas().size() != partes.get(0).columnas().size()) {
                throw new IllegalArgumentException("Los SELECT de un UNION deben tener el mismo número de columnas");
            }
        }

        for (int k = 0; k < partes.get(0).columnas().size(); k++) {

            List<String> tipos = new ArrayList<>();

            for (int p = 0; p < partes.size(); p++) {
                tipos.add(esNull(selects.get(p), k) ? null : partes.get(p).columnas().get(k).getTipo());
            }

            String comun = tipoComun(tipos, "UNION");
            columnas.add(new Column(partes.get(0).columnas().get(k).getNombre(), comun == null ? "TEXT" : comun));
        }

        // ORDER BY ve las columnas del resultado, no las de las tablas
        Ambito.Fuente resultado = new Ambito.Fuente("", columnas);
        Ambito ambito = new Ambito(exterior);
        ambito.agregar(resultado);

        List<Supplier<Object>> claves = select.orden().stream()
                .map(o -> compilar(o.expresion(), ambito, contexto).valor()).toList();

        if (ultima >= 0) {
            explicacion.add("quitar repetidas en memoria");
        }

        if (!claves.isEmpty()) {
            explicacion.add("ordenar en memoria");
        }

        Ambito sinTablas = new Ambito(exterior);
        Supplier<Object> limite = limite("LIMIT", select.limite(), sinTablas, contexto);
        Supplier<Object> desplazamiento = limite("OFFSET", select.desplazamiento(), sinTablas, contexto);

        return new Consulta(columnas, destino -> {

            int saltar = desplazamiento == null ? 0 : (Integer) desplazamiento.get();
            int maximo = limite == null ? Integer.MAX_VALUE : (Integer) limite.get();

            if (maximo == 0) {
                return;
            }

            Entrega entrega = new Entrega(destino, select.orden(), saltar, maximo);
            Set<List<Object>> distintas = new HashSet<>();
            boolean[] seguir = {true};

            for (int p = 0; p < partes.size() && seguir[0]; p++) {

                boolean quitar = p <= ultima;

                partes.get(p).recorrido().accept(original -> {

                    comprobarTiempo();

                    List<Object> valores = new ArrayList<>(original.getValores());

                    for (int k = 0; k < valores.size(); k++) {
                        if (Tipos.esNumerico(columnas.get(k).getTipo())) {
                            valores.set(k, Tipos.convertir(valores.get(k), columnas.get(k).getTipo(), zona));
                        }
                    }

                    Row fila = new Row(valores);
                    resultado.fila = valores;

                    seguir[0] = quitar && !distintas.add(llaves(fila)) || entrega.agregar(fila, claves);
                    return seguir[0];
                });
            }

            if (seguir[0]) {
                entrega.terminar();
            }
        }, explicacion);
    }

    // Un NULL escrito en la consulta vale para cualquier tipo
    private static boolean esNull(Select select, int columna) {
        return !select.uniones().isEmpty() ? select.uniones().stream().allMatch(u -> esNull(u.select(), columna))
                : !select.columnas().isEmpty()
                && select.columnas().get(columna).expresion() instanceof Expression.Literal l && l.valor() == null;
    }

    // Para saber si dos filas son iguales: 1.0 y 1.00 lo son
    private static List<Object> llaves(Row fila) {
        return fila.getValores().stream().map(Tipos::llave).toList();
    }

    // null es NULL y vale para cualquiera; los números se convierten al tipo en que caben todos
    private static String tipoComun(List<String> tipos, String donde) {

        String comun = null;

        for (String tipo : tipos) {

            if (tipo == null || tipo.equals(comun)) {
                continue;
            }

            if (comun != null && !(Tipos.esNumerico(comun) && Tipos.esNumerico(tipo))) {
                throw new IllegalArgumentException(donde + " no puede mezclar " + comun + " y " + tipo);
            }

            comun = comun == null ? tipo : Tipos.comun(comun, tipo);
        }

        return comun;
    }

    // Las columnas de un SELECT o de RETURNING. pedidas vacía es *
    private void proyectar(
            List<Select.Columna> pedidas, Ambito ambito, Contexto contexto, List<Column> columnas, List<Supplier<Object>> valores
    ) {

        if (pedidas.isEmpty()) {
            for (Ambito.Fuente fuente : ambito.fuentes) {
                for (int k = 0; k < fuente.columnas.size(); k++) {
                    int indice = k;
                    columnas.add(fuente.columnas.get(k));
                    valores.add(() -> fuente.fila.get(indice));
                }
            }
        }

        for (Select.Columna columna : pedidas) {
            Compilada compilada = compilar(columna.expresion(), ambito, contexto);
            columnas.add(new Column(nombreVisible(columna), compilada.tipo() == null ? "TEXT" : compilada.tipo()));
            valores.add(compilada.valor());
        }
    }

    // Con DISTINCT, ordenar por algo que no está en el resultado no tiene una sola respuesta
    private static boolean estaEnSelect(Expression orden, Select select, Ambito ambito) {

        Expression buscada = orden instanceof Expression.Llamada l && l.nombre().equals("ORDER COLLATE")
                ? l.argumentos().get(0) : orden;

        return select.columnas().isEmpty() || select.columnas().stream().anyMatch(c -> c.expresion().equals(buscada)
                || c.expresion() instanceof Expression.Nombre a && buscada instanceof Expression.Nombre b
                && ambito.resolver(a).equals(ambito.resolver(b)));
    }

    private Consulta compilarSelect(Select select, Ambito exterior, Contexto contexto) {

        Ambito ambito = new Ambito(exterior);
        List<Planificador.Tabla> tablas = new ArrayList<>();

        for (Select.Tabla tabla : select.tablas()) {

            if (tabla.derivada() != null) {
                tablas.add(derivada(tabla, ambito, exterior, contexto));
                continue;
            }

            Consulta sistema = catalog.existeTabla(tabla.nombre()) ? null : delSistema(tabla.nombre(), contexto);

            if (sistema != null) {
                Ambito.Fuente fuente = new Ambito.Fuente(tabla.alias() != null ? tabla.alias()
                        : tabla.nombre().substring(tabla.nombre().indexOf('.') + 1), sistema.columnas());
                ambito.agregar(fuente);
                tablas.add(new Planificador.Tabla(fuente, null, tabla.externa(), tabla.conserva(),
                        filtros(tabla.on(), ambito, contexto), new Planificador.Derivada(sistema::filas, Set.of(), true)));
                continue;
            }

            TableSchema schema = abrir(tabla.nombre(), Privilege.SELECT, contexto);
            Ambito.Fuente fuente = new Ambito.Fuente(
                    tabla.alias() == null ? tabla.nombre() : tabla.alias(), schema.getColumnas()
            );

            ambito.agregar(fuente);

            // Cada ON solo ve las tablas que ya aparecieron
            tablas.add(new Planificador.Tabla(
                    fuente, schema, tabla.externa(), tabla.conserva(), filtros(tabla.on(), ambito, contexto)
            ));
        }

        List<Planificador.Filtro> where = filtros(select.where(), ambito, contexto);

        boolean agrupada = !select.grupo().isEmpty() || select.having() != null
                || select.columnas().stream().anyMatch(c -> tieneAgregado(c.expresion()))
                || select.orden().stream().anyMatch(o -> tieneAgregado(o.expresion()));

        List<Supplier<Object>> grupo = new ArrayList<>();
        List<Acumulador> acumuladores = new ArrayList<>();

        if (agrupada) {

            if (select.columnas().isEmpty()) {
                throw new IllegalArgumentException("SELECT * no se puede agrupar: indica las columnas");
            }

            Set<Ambito.Referencia> agrupadas = new HashSet<>();

            for (Expression clave : select.grupo()) {

                grupo.add(compilar(clave, ambito, contexto).valor());

                if (clave instanceof Expression.Nombre nombre) {
                    agrupadas.add(ambito.resolver(nombre));
                }
            }

            ambito.agrupadas = agrupadas;
            agrupacion = new Agrupacion(ambito, select.grupo(), acumuladores);
        }

        Supplier<Object> having = condicion(select.having(), ambito, contexto);

        List<Column> columnas = new ArrayList<>();
        List<Supplier<Object>> valores = new ArrayList<>();
        List<Ventana> conVentana = new ArrayList<>();
        ventanas = conVentana;

        proyectar(select.columnas(), ambito, contexto, columnas, valores);

        List<Supplier<Object>> claves = new ArrayList<>();

        for (Order orden : select.orden()) {

            Expression expresion = sustituirAlias(orden.expresion(), select);

            if (select.distinto() && !estaEnSelect(expresion, select, ambito)) {
                throw new IllegalArgumentException("Con DISTINCT, ORDER BY solo puede usar lo que está en el SELECT");
            }

            claves.add(compilar(expresion, ambito, contexto).valor());
        }

        ambito.agrupadas = null;
        agrupacion = null;
        ventanas = null;

        if (select.espera() != null) {
            abrir(select.tablas().get(0).nombre(), Privilege.UPDATE, contexto);
        }

        Ambito.Fuente fuenteOrden = null;
        List<Integer> columnasOrden = agrupada ? List.of() : columnasOrden(select, ambito);

        if (!columnasOrden.isEmpty()) {
            fuenteOrden = ambito.resolver(
                    (Expression.Nombre) sustituirAlias(select.orden().get(0).expresion(), select)).fuente();
        }

        Planificador.Plan plan = planificador.planificar(
                tablas, where, ambito.correlacionado, fuenteOrden, columnasOrden, select.limite() != null
        );

        boolean ordenar = !claves.isEmpty() && !plan.ordenado();
        List<String> explicacion = new ArrayList<>(plan.texto());

        if (agrupada) {
            explicacion.add("agrupar en memoria");
        }

        if (!conVentana.isEmpty()) {
            explicacion.add("calcular ventanas en memoria");
        }

        if (select.distinto()) {
            explicacion.add("quitar repetidas en memoria");
        }

        if (ordenar) {
            explicacion.add("ordenar en memoria");
        }

        // No pueden usar columnas: valen lo mismo para toda la consulta
        Ambito sinTablas = new Ambito(exterior);
        Supplier<Object> limite = limite("LIMIT", select.limite(), sinTablas, contexto);
        Supplier<Object> desplazamiento = limite("OFFSET", select.desplazamiento(), sinTablas, contexto);

        return new Consulta(columnas, destino -> {

            record Grupo(List<List<Object>> filas, List<Estado> estados) {
            }

            int saltar = desplazamiento == null ? 0 : (Integer) desplazamiento.get();
            int maximo = limite == null ? Integer.MAX_VALUE : (Integer) limite.get();

            if (maximo == 0) {
                return;
            }

            // Con FOR UPDATE, solo se bloquean las filas que salen
            Map<Row, StorageEngine.Ubicacion> lugares = new IdentityHashMap<>();
            Predicate<Row> salida = select.espera() == null ? destino : fila -> {
                bloquear(lugares.get(fila), select.espera());
                return destino.test(fila);
            };

            Entrega entrega = new Entrega(salida, ordenar ? select.orden() : List.of(), saltar, maximo);
            Set<List<Object>> distintas = new HashSet<>();

            BooleanSupplier entregar = () -> {

                Row fila = new Row(calcular(valores));

                if (select.espera() != null) {

                    StorageEngine.Ubicacion lugar = ambito.fuentes.get(0).ubicacion;

                    if (select.espera() == Select.Espera.SALTAR && !storage.estaLibre(lugar)) {
                        return true;
                    }

                    lugares.put(fila, lugar);
                }

                return select.distinto() && !distintas.add(llaves(fila)) || entrega.agregar(fila, claves);
            };

            List<Visitada> visitadas = new ArrayList<>();

            BooleanSupplier resolver = conVentana.isEmpty() ? entregar : () -> {
                conVentana.forEach(Ventana::anotar);
                visitadas.add(new Visitada(
                        ambito.fuentes.stream().map(f -> f.fila).toList(), acumuladores.stream().map(a -> a.actual).toList()));
                return true;
            };

            Map<List<Object>, Grupo> grupos = new LinkedHashMap<>();

            BooleanSupplier visitar = !agrupada ? resolver : () -> {

                List<Object> llave = calcular(grupo);
                llave.replaceAll(Tipos::llave);

                Grupo actual = grupos.computeIfAbsent(llave, k -> new Grupo(
                        ambito.fuentes.stream().map(f -> f.fila).toList(),
                        acumuladores.stream().map(a -> a.nuevo()).toList()
                ));

                for (int k = 0; k < acumuladores.size(); k++) {
                    actual.estados().get(k).agregar(acumuladores.get(k).argumento.get());
                }

                return true;
            };

            // Sin tablas no hay ningún nivel que compruebe el WHERE
            if (!tablas.isEmpty() || cumplen(where.stream().map(Planificador.Filtro::valor).toList())) {
                recorrer(plan.niveles(), visitar);
            }

            // Sin GROUP BY siempre hay un grupo, aunque no haya filas: COUNT(*) da 0
            if (agrupada && select.grupo().isEmpty() && grupos.isEmpty()) {
                grupos.put(List.of(), new Grupo(
                        List.of(), acumuladores.stream().map(a -> a.nuevo()).toList()
                ));
            }

            for (Grupo terminado : grupos.values()) {

                for (int k = 0; k < terminado.filas().size(); k++) {
                    ambito.fuentes.get(k).fila = terminado.filas().get(k);
                }

                for (int k = 0; k < acumuladores.size(); k++) {
                    acumuladores.get(k).actual = terminado.estados().get(k);
                }

                if (having.get() == Boolean.TRUE && !resolver.getAsBoolean()) {
                    return;
                }
            }

            conVentana.forEach(Ventana::terminar);

            for (int i = 0; i < visitadas.size(); i++) {

                comprobarTiempo();

                for (int k = 0; k < visitadas.get(i).filas().size(); k++) {
                    ambito.fuentes.get(k).fila = visitadas.get(i).filas().get(k);
                }

                for (int k = 0; k < acumuladores.size(); k++) {
                    acumuladores.get(k).actual = visitadas.get(i).estados().get(k);
                }

                int fila = i;
                conVentana.forEach(v -> v.actual = fila);

                if (!entregar.getAsBoolean()) {
                    return;
                }
            }

            entrega.terminar();
        }, explicacion);
    }

    private void bloquear(StorageEngine.Ubicacion fila, Select.Espera espera) {
        if (espera == Select.Espera.FALLAR && !storage.estaLibre(fila)) {
            throw new IllegalStateException("La fila está bloqueada por otra transacción");
        }
        storage.bloquear(List.of(fila));
    }

    // Una consulta en el FROM. Las que no son LATERAL no ven las demás tablas
    private Planificador.Tabla derivada(Select.Tabla tabla, Ambito ambito, Ambito exterior, Contexto contexto) {

        Select.Derivada derivada = tabla.derivada();
        Set<Ambito.Fuente> depende = Set.of();
        Consulta consulta;

        if (derivada.compartida) {

            consulta = vista(derivada, contexto);

            // Cambia en cada paso: nada de lo que la rodea se puede calcular una sola vez
            if (!(consulta.recorrido() instanceof Repetible)) {
                ambito.correlacionado = true;
                for (Ambito fuera = exterior; fuera != null; fuera = fuera.padre) {
                    fuera.correlacionado = true;
                }
            }

        } else if (derivada.lateral) {
            ambito.usadas = new HashSet<>();
            consulta = compilarSubconsulta(derivada.select, ambito, contexto, false);
            depende = ambito.usadas;
            ambito.usadas = null;
        } else {
            consulta = compilarSubconsulta(derivada.select, exterior, contexto, false);
        }

        Ambito.Fuente fuente = new Ambito.Fuente(
                tabla.alias() == null ? tabla.nombre() : tabla.alias(), renombrar(consulta.columnas(), derivada));

        ambito.agregar(fuente);

        return new Planificador.Tabla(
                fuente, null, tabla.externa(), tabla.conserva(), filtros(tabla.on(), ambito, contexto),
                new Planificador.Derivada(consulta::filas, depende, consulta.recorrido() instanceof Repetible));
    }

    // Lo que no se nombra conserva su nombre. Sin DEFAULT ni nada más que fuera de la tabla original
    private static List<Column> renombrar(List<Column> columnas, Select.Derivada derivada) {

        if (derivada.columnas.size() > columnas.size()) {
            throw new IllegalArgumentException(derivada.nombre + " tiene " + columnas.size()
                    + " columnas y se indicaron " + derivada.columnas.size() + " nombres");
        }

        List<Column> nuevas = new ArrayList<>();

        for (int k = 0; k < columnas.size(); k++) {
            nuevas.add(new Column(k < derivada.columnas.size() ? derivada.columnas.get(k) : columnas.get(k).getNombre(),
                    columnas.get(k).getTipo()));
        }

        return nuevas;
    }

    // Una tabla de WITH. Se compila una vez por instrucción y sus filas se calculan la primera vez que hacen falta.
    // shortcut: dentro de una subconsulta no ve las columnas de fuera, usar LATERAL para eso
    private Consulta vista(Select.Derivada derivada, Contexto contexto) {

        Consulta conocida = vistas.get(derivada);

        if (conocida != null) {
            return conocida;
        }

        if (vistas.containsKey(derivada)) {
            throw new IllegalArgumentException(derivada.nombre
                    + " se usa a sí misma: necesita (SELECT inicial UNION [ALL] SELECT ... FROM " + derivada.nombre + ")");
        }

        vistas.put(derivada, null);

        Consulta consulta = derivada.recursiva ? compilarRecursiva(derivada, contexto)
                : compilarSubconsulta(derivada.select, contexto.ambito(), contexto, false);

        vistas.put(derivada, consulta);

        return consulta;
    }

    // El primer SELECT da las filas iniciales. Los demás se repiten, viendo cada vez solo las filas nuevas
    private Consulta compilarRecursiva(Select.Derivada derivada, Contexto contexto) {

        Select select = derivada.select;

        if (select.uniones().size() < 2 || !select.orden().isEmpty() || select.limite() != null || select.desplazamiento() != null) {
            throw new IllegalArgumentException(derivada.nombre
                    + " es recursiva: necesita SELECT ... UNION [ALL] SELECT ..., sin ORDER BY ni LIMIT");
        }

        boolean todas = select.uniones().stream().skip(1).allMatch(Select.Union::todas);

        Consulta inicial = compilar(select.uniones().get(0).select(), contexto.ambito(), contexto);
        List<Column> columnas = renombrar(inicial.columnas(), derivada);

        // No es Repetible: cambia en cada paso
        vistas.put(derivada, new Consulta(columnas, destino -> pasos.get(derivada).stream().allMatch(destino), List.of()));

        List<Consulta> siguientes = new ArrayList<>();

        for (Select.Union union : select.uniones().subList(1, select.uniones().size())) {

            Ambito puente = new Ambito(contexto.ambito());
            Consulta parte = compilar(union.select(), puente, contexto);

            if (!puente.correlacionado) {
                throw new IllegalArgumentException("En " + derivada.nombre + ", todos los SELECT menos el primero deben usarla");
            }

            if (parte.columnas().size() != columnas.size()) {
                throw new IllegalArgumentException("Los SELECT de un UNION deben tener el mismo número de columnas");
            }

            for (int k = 0; k < columnas.size(); k++) {
                tipoComun(Arrays.asList(columnas.get(k).getTipo(), esNull(union.select(), k) ? null
                        : parte.columnas().get(k).getTipo()), "UNION");
            }

            siguientes.add(parte);
        }

        return repetible(new Consulta(columnas, destino -> {

            List<Row> resultado = new ArrayList<>();
            Set<List<Object>> distintas = new HashSet<>();
            List<Row> nuevas = new ArrayList<>();

            Predicate<Row> agregar = original -> {

                comprobarTiempo();

                List<Object> valores = new ArrayList<>(original.getValores());

                for (int k = 0; k < valores.size(); k++) {
                    if (Tipos.esNumerico(columnas.get(k).getTipo())) {
                        valores.set(k, Tipos.convertir(valores.get(k), columnas.get(k).getTipo(), zona));
                    }
                }

                Row fila = new Row(valores);

                if (todas || distintas.add(llaves(fila))) {
                    nuevas.add(fila);
                }

                if (resultado.size() + nuevas.size() > MAX_RECURSIVAS) {
                    throw new IllegalArgumentException(derivada.nombre + " supera " + MAX_RECURSIVAS
                            + " filas: comprueba que la recursión termina");
                }

                return true;
            };

            inicial.recorrido().accept(agregar);

            while (!nuevas.isEmpty()) {
                resultado.addAll(nuevas);
                pasos.put(derivada, List.copyOf(nuevas));
                nuevas.clear();
                siguientes.forEach(parte -> parte.recorrido().accept(agregar));
            }

            pasos.remove(derivada);
            resultado.stream().allMatch(destino);

        }, inicial.plan()));
    }

    // Si basta con leer un índice en su orden: columnas de una sola tabla, en ascendente y de un tipo
    // que el índice guarda entero
    private static List<Integer> columnasOrden(Select select, Ambito ambito) {

        List<Integer> columnas = new ArrayList<>();
        Ambito.Fuente fuente = null;

        for (Order orden : select.orden()) {

            if (orden.descendente() || !(sustituirAlias(orden.expresion(), select) instanceof Expression.Nombre nombre)) {
                return List.of();
            }

            Ambito.Referencia referencia = ambito.resolver(nombre);
            String tipo = referencia.columna().getTipo();

            if (referencia.fuente() == null || !ambito.fuentes.contains(referencia.fuente())
                    || fuente != null && referencia.fuente() != fuente || tipo.equals("TEXT") || tipo.equals("BLOB")) {
                return List.of();
            }

            fuente = referencia.fuente();
            columnas.add(referencia.indice());
        }

        return columnas;
    }

    private Supplier<Object> limite(String nombre, Expression expresion, Ambito ambito, Contexto contexto) {

        // Como en PostgreSQL, un parámetro NULL es no tener límite
        if (expresion == null || expresion instanceof Expression.Literal l && l.parametro() && l.valor() == null) {
            return null;
        }

        Supplier<Object> valor = deducir(compilar(expresion, ambito, contexto), expresion, "INT").valor();

        return () -> {

            if (valor.get() instanceof Integer cantidad && cantidad >= 0) {
                return cantidad;
            }

            throw new IllegalArgumentException(nombre + " necesita un número que no sea negativo");
        };
    }

    // Todas las combinaciones y, después, las filas de los RIGHT y FULL JOIN que no estuvieron en ninguna
    private void recorrer(List<Planificador.Nivel> niveles, BooleanSupplier visitar) {

        List<Set<Long>> usadas = niveles.stream().map(n -> (Set<Long>) new HashSet<Long>()).toList();

        if (!combinar(0, niveles, usadas, visitar)) {
            return;
        }

        for (int i = 0; i < niveles.size(); i++) {

            Planificador.Nivel nivel = niveles.get(i);

            if (nivel.todas() == null) {
                continue;
            }

            niveles.subList(0, i).forEach(Interprete::vaciar);

            for (StorageEngine.Ubicacion ubicacion : nivel.todas().get()) {

                comprobarTiempo();

                if (usadas.get(i).contains(posicion(ubicacion))) {
                    continue;
                }

                nivel.fuente().fila = ubicacion.fila().getValores();
                nivel.fuente().ubicacion = ubicacion;

                if (cumplen(nivel.despues()) && !combinar(i + 1, niveles, usadas, visitar)) {
                    return;
                }
            }
        }
    }

    private static long posicion(StorageEngine.Ubicacion ubicacion) {
        return (long) ubicacion.pageId() << 16 | ubicacion.slot();
    }

    private static void vaciar(Planificador.Nivel nivel) {
        nivel.fuente().fila = Collections.nCopies(nivel.fuente().columnas.size(), null);
    }

    // Prueba cada combinación de filas hasta que visitar devuelva false. En un LEFT JOIN sin coincidencias,
    // la tabla derecha vale NULL. Anota en usadas las filas que coinciden, si hacen falta después
    private boolean combinar(
            int i, List<Planificador.Nivel> niveles, List<Set<Long>> usadas, BooleanSupplier visitar
    ) {

        if (i == niveles.size()) {
            return visitar.getAsBoolean();
        }

        Planificador.Nivel nivel = niveles.get(i);
        boolean coincide = false;

        for (StorageEngine.Ubicacion ubicacion : nivel.acceso().get()) {

            comprobarTiempo();
            nivel.fuente().fila = ubicacion.fila().getValores();
            nivel.fuente().ubicacion = ubicacion;

            if (!cumplen(nivel.on())) {
                continue;
            }

            coincide = true;

            if (nivel.todas() != null) {
                usadas.get(i).add(posicion(ubicacion));
            }

            if (cumplen(nivel.despues()) && !combinar(i + 1, niveles, usadas, visitar)) {
                return false;
            }
        }

        if (!coincide && nivel.externa()) {
            vaciar(nivel);
            return !cumplen(nivel.despues()) || combinar(i + 1, niveles, usadas, visitar);
        }

        return true;
    }

    private static boolean cumplen(List<Supplier<Object>> condiciones) {

        for (Supplier<Object> condicion : condiciones) {
            if (condicion.get() != Boolean.TRUE) {
                return false;
            }
        }

        return true;
    }

    private List<Planificador.Filtro> filtros(Expression condicion, Ambito ambito, Contexto contexto) {

        List<Planificador.Filtro> filtros = new ArrayList<>();

        for (Expression parte : Planificador.separar(condicion)) {

            ambito.usadas = new HashSet<>();
            Supplier<Object> valor = condicion(parte, ambito, contexto);
            Set<Ambito.Fuente> usadas = ambito.usadas;
            ambito.usadas = null;

            filtros.add(new Planificador.Filtro(valor, usadas, comparaciones(parte, ambito, contexto)));
        }

        return filtros;
    }

    // "columna = valor", también al revés: permite buscar en la tabla sin recorrerla entera
    // shortcut: con un patrón que sale de una columna o variable no se usa el índice, calcularlo al ejecutar si hace falta
    private static boolean esPatronFijo(Expression patron) {
        return switch (patron) {
            case Expression.Literal l -> true;
            case Expression.Binaria b -> b.operador().equals("||") && esPatronFijo(b.izquierda()) && esPatronFijo(b.derecha());
            case Expression.Llamada l -> l.nombre().equals("LIKE ESCAPE") && l.argumentos().stream().allMatch(Interprete::esPatronFijo);
            default -> false;
        };
    }

    // Lo que hay antes del primer % o _
    private static String prefijo(String patron) {

        StringBuilder prefijo = new StringBuilder();

        for (int i = 0; i < patron.length() && patron.charAt(i) != '%' && patron.charAt(i) != '_'; i++) {
            if (patron.charAt(i) == '\\' && i + 1 < patron.length()) {
                i++;
            }
            prefijo.append(patron.charAt(i));
        }

        return prefijo.toString();
    }

    record RutaDe(Expression.Nombre columna, Index.Ruta ruta) {
    }

    // Lo que usa un índice sobre un campo JSON: columna -> paso ->> paso, con o sin CAST. null si no es eso
    static RutaDe rutaDe(Expression expresion) {

        String tipo = expresion instanceof Expression.Conversion c ? c.tipo() : "TEXT";
        Expression actual = expresion instanceof Expression.Conversion c ? c.expresion() : expresion;
        LinkedList<Object> pasos = new LinkedList<>();

        while (actual instanceof Expression.Binaria b && b.operador().equals(pasos.isEmpty() ? "->>" : "->")
                && b.derecha() instanceof Expression.Literal l && (l.valor() instanceof String || l.valor() instanceof Integer)) {
            pasos.addFirst(l.valor());
            actual = b.izquierda();
        }

        return !pasos.isEmpty() && actual instanceof Expression.Nombre nombre
                ? new RutaDe(nombre, new Index.Ruta(List.copyOf(pasos), tipo)) : null;
    }

    private record CampoUsado(Ambito.Fuente fuente, Object campo, String tipo) {
    }

    // null si un índice no puede servir para buscar por esta expresión
    private static CampoUsado campo(Expression expresion, Ambito ambito) {

        RutaDe ruta = rutaDe(expresion);

        if (ruta == null && !(expresion instanceof Expression.Nombre)) {
            return null;
        }

        Ambito.Referencia referencia = ambito.resolver(ruta == null ? (Expression.Nombre) expresion : ruta.columna());

        if (!ambito.fuentes.contains(referencia.fuente())) {
            return null;
        }

        return ruta == null ? new CampoUsado(referencia.fuente(), referencia.indice(), referencia.columna().getTipo())
                : new CampoUsado(referencia.fuente(), new Index.Campo(referencia.indice(), ruta.ruta()), Tipos.base(ruta.ruta().tipo()));
    }

    private List<Planificador.Comparacion> comparaciones(Expression condicion, Ambito ambito, Contexto contexto) {

        List<Planificador.Comparacion> encontradas = new ArrayList<>();

        if (condicion instanceof Expression.Binaria b && b.operador().equals("LIKE")
                && esPatronFijo(b.derecha())) {

            CampoUsado campo = campo(b.izquierda(), ambito);
            String prefijo = compilar(b.derecha(), ambito, contexto).valor().get() instanceof String patron ? prefijo(patron) : "";

            if (!prefijo.isEmpty() && campo != null && campo.tipo().equals("TEXT")) {
                encontradas.add(new Planificador.Comparacion(
                        campo.fuente(), campo.campo(), "LIKE", () -> new Tipos.Prefijo(prefijo), Set.of()));
            }

            return encontradas;
        }

        if (!(condicion instanceof Expression.Binaria binaria)
                || !Set.of("=", "<", "<=", ">", ">=").contains(binaria.operador())) {
            return encontradas;
        }

        for (boolean alReves : new boolean[]{false, true}) {

            Expression lado = alReves ? binaria.derecha() : binaria.izquierda();
            Expression otro = alReves ? binaria.izquierda() : binaria.derecha();

            CampoUsado campo = campo(lado, ambito);

            if (campo == null) {
                continue;
            }

            ambito.usadas = new HashSet<>();
            String tipo = campo.tipo();
            Compilada compilada = adaptar(compilar(otro, ambito, contexto), otro, tipo);
            Set<Ambito.Fuente> usadas = ambito.usadas;
            ambito.usadas = null;

            // Se busca con el tipo de la columna: en una INT no se puede buscar 2.5
            boolean numerica = Tipos.esNumerico(tipo);
            Supplier<Object> valor = numerica
                    ? () -> Tipos.convertir(compilada.valor().get(), tipo, zona) : compilada.valor();

            if (!usadas.contains(campo.fuente())
                    && (!numerica || Tipos.comun(tipo, compilada.tipo()).equals(tipo))) {
                encontradas.add(new Planificador.Comparacion(
                        campo.fuente(), campo.campo(),
                        alReves ? alReves(binaria.operador()) : binaria.operador(), valor, usadas
                ));
            }
        }

        return encontradas;
    }

    private static String alReves(String operador) {
        return operador.startsWith("<") ? operador.replace('<', '>') : operador.replace('>', '<');
    }

    // Sin entrar en subconsultas: sus COUNT, SUM... son suyos
    private static boolean tieneAgregado(Expression expresion) {
        return switch (expresion) {
            case Expression.Agregado agregado -> true;
            case Expression.Ventana v -> v.particion().stream().anyMatch(Interprete::tieneAgregado)
                    || v.orden().stream().anyMatch(o -> tieneAgregado(o.expresion()))
                    || argumentos(v.funcion()).stream().anyMatch(Interprete::tieneAgregado);
            case Expression.Binaria b -> tieneAgregado(b.izquierda()) || tieneAgregado(b.derecha());
            case Expression.Negacion negacion -> tieneAgregado(negacion.expresion());
            case Expression.EsNulo esNulo -> tieneAgregado(esNulo.expresion());
            case Expression.Conversion conversion -> tieneAgregado(conversion.expresion());
            case Expression.Llamada llamada -> llamada.argumentos().stream().anyMatch(Interprete::tieneAgregado);
            case Expression.EnLista l -> tieneAgregado(l.expresion()) || l.valores().stream().anyMatch(Interprete::tieneAgregado);
            case Expression.EnSubconsulta en -> tieneAgregado(en.expresion());
            case Expression.Entre e -> tieneAgregado(e.expresion()) || tieneAgregado(e.desde()) || tieneAgregado(e.hasta());
            case Expression.Caso c -> c.operando() != null && tieneAgregado(c.operando()) || tieneAgregado(c.sino())
                    || c.ramas().stream().anyMatch(r -> tieneAgregado(r.cuando()) || tieneAgregado(r.entonces()));
            default -> false;
        };
    }

    private static List<Expression> argumentos(Expression funcion) {
        return funcion instanceof Expression.Llamada llamada ? llamada.argumentos()
                : funcion instanceof Expression.Agregado a && a.argumento() != null ? List.of(a.argumento()) : List.of();
    }

    private static List<Object> calcular(List<Supplier<Object>> expresiones) {

        List<Object> valores = new ArrayList<>();

        for (Supplier<Object> expresion : expresiones) {
            valores.add(expresion.get());
        }

        return valores;
    }

    private static String nombreVisible(Select.Columna columna) {

        if (columna.alias() != null) {
            return columna.alias();
        }

        return switch (columna.expresion()) {
            case Expression.Nombre nombre -> nombre.nombre();
            case Expression.Llamada llamada -> llamada.nombre();
            case Expression.Agregado agregado -> agregado.funcion().toLowerCase(Locale.ROOT);
            case Expression.Ventana ventana -> nombreVisible(new Select.Columna(ventana.funcion(), null)).toLowerCase(Locale.ROOT);
            default -> "expresion";
        };
    }

    // ORDER BY también acepta los alias del SELECT
    private static Expression sustituirAlias(Expression expresion, Select select) {

        if (expresion instanceof Expression.Nombre nombre && nombre.calificador() == null) {
            for (Select.Columna columna : select.columnas()) {
                if (nombre.nombre().equalsIgnoreCase(columna.alias())) {
                    return columna.expresion();
                }
            }
        }

        return expresion;
    }

    // =====================================
    // INSERT, UPDATE Y DELETE
    // =====================================

    private Consulta modificarYDevolver(Modificacion cambio, Contexto contexto) {

        // Ver las filas es leer la tabla
        TableSchema schema = abrir(cambio.getTableName(), Privilege.SELECT, contexto);
        Ambito.Fuente fuente = new Ambito.Fuente(cambio.getTableName(), schema.getColumnas());
        Ambito ambito = new Ambito(contexto.ambito());
        ambito.agregar(fuente);

        List<Column> columnas = new ArrayList<>();
        List<Supplier<Object>> valores = new ArrayList<>();
        proyectar(cambio.getDevolver(), ambito, contexto, columnas, valores);

        List<List<Object>> cambiadas = switch (cambio) {
            case Insert insert -> insertar(insert, contexto);
            case Update update -> actualizar(update, contexto);
            case Delete delete -> eliminar(delete, contexto);
            default -> throw new IllegalArgumentException("Instrucción no soportada");
        };

        List<Row> filas = new ArrayList<>();

        for (List<Object> nueva : cambiadas) {
            comprobarTiempo();
            fuente.fila = nueva;
            filas.add(new Row(calcular(valores)));
        }

        return new Consulta(columnas, destino -> filas.stream().allMatch(destino), List.of());
    }

    // Devuelve las filas tal como quedaron guardadas
    private List<List<Object>> insertar(Insert insert, Contexto contexto) {

        TableSchema schema = abrir(insert.getTableName(), Privilege.INSERT, contexto);
        List<List<Object>> nuevas = new ArrayList<>();

        // Todas las filas antes de insertar la primera: pueden salir de la misma tabla
        for (List<Object> valores : valores(insert, schema, contexto)) {

            comprobarTiempo();

            List<Object> nueva = repartir(schema, insert.getColumnas(), valores);

            for (int k = 0; k < Math.min(nueva.size(), schema.getColumnas().size()); k++) {
                nueva.set(k, asignable(schema.getColumnas().get(k), nueva.get(k)));
            }

            StorageEngine.validar(schema, nueva);
            nuevas.add(nueva);
        }

        Consumer<List<Object>> checks = checks(schema);
        Conflictos conflictos = insert.getConflicto() == null ? null : conflictos(insert, schema, contexto);
        List<List<Object>> guardadas = new ArrayList<>();

        bloquear(schema, () -> {

            List<List<Object>> insertadas = new ArrayList<>();

            for (List<Object> nueva : nuevas) {

                comprobarTiempo();
                disparar(true, Privilege.INSERT, schema, null, nueva, contexto);
                checks.accept(nueva);

                if (conflictos != null && conflictos.resolver() != null) {
                    conflictos.comprobarRepetida(nueva);
                }

                StorageEngine.Ubicacion otra = conflictos == null ? null : conflictos.buscar(nueva);

                if (otra == null) {
                    storage.insertar(schema, nueva);
                    insertadas.add(nueva);
                    guardadas.add(nueva);
                } else if (conflictos.resolver() != null) {
                    List<Object> cambiada = conflictos.resolver().apply(otra, nueva);
                    if (cambiada != null) {
                        guardadas.add(cambiada);
                    }
                }
            }

            comprobarForaneas(schema, insertadas);
            insertadas.forEach(nueva -> disparar(false, Privilege.INSERT, schema, null, nueva, contexto));
        });

        return guardadas;
    }

    // indices: las claves que se miran. resolver cambia la fila que ya estaba y la devuelve, o null si no cumple
    // el WHERE; es null con DO NOTHING
    private record Conflictos(
            TableSchema schema, StorageEngine storage, List<Index> indices, Set<List<Object>> tocadas,
            BiFunction<StorageEngine.Ubicacion, List<Object>, List<Object>> resolver
    ) {
        // La segunda pisaría en silencio lo que hizo la primera
        void comprobarRepetida(List<Object> nueva) {

            List<Object> clave = new ArrayList<>(indices.get(0).clave(nueva));

            if (!clave.contains(null)) {
                clave.replaceAll(Tipos::llave);
                if (!tocadas.add(clave)) {
                    throw new IllegalArgumentException("ON CONFLICT DO UPDATE no puede cambiar dos veces la misma fila");
                }
            }
        }

        // La fila que ya tiene alguna de las claves de la nueva, o null
        StorageEngine.Ubicacion buscar(List<Object> nueva) {

            for (Index indice : indices) {

                List<Object> clave = indice.clave(nueva);

                if (!clave.contains(null)) {
                    for (StorageEngine.Ubicacion otra : storage.buscar(schema, indice, clave)) {
                        return otra;
                    }
                }
            }

            return null;
        }
    }

    private Conflictos conflictos(Insert insert, TableSchema schema, Contexto contexto) {

        Insert.Conflicto conflicto = insert.getConflicto();
        Set<Integer> columnas = new HashSet<>(conflicto.columnas().stream().map(schema::indiceColumna).toList());

        List<Index> indices = schema.getIndices().stream().filter(Index::unico)
                .filter(i -> columnas.isEmpty() || i.ruta() == null && columnas.equals(new HashSet<>(i.columnas()))).toList();

        if (indices.isEmpty() && !columnas.isEmpty()) {
            throw new IllegalArgumentException("ON CONFLICT necesita una clave primaria o única con esas columnas: "
                    + String.join(", ", conflicto.columnas()));
        }

        if (conflicto.asignaciones() == null) {
            return new Conflictos(schema, storage, indices, Set.of(), null);
        }

        abrir(insert.getTableName(), Privilege.UPDATE, contexto);
        abrir(insert.getTableName(), Privilege.SELECT, contexto);

        Ambito ambito = new Ambito(contexto.ambito());
        Ambito.Fuente actual = new Ambito.Fuente(insert.getTableName(), schema.getColumnas());
        Ambito.Fuente excluida = new Ambito.Fuente("EXCLUDED", schema.getColumnas());
        ambito.agregar(actual);
        ambito.agregar(excluida);

        Map<Integer, Supplier<Object>> cambios = cambios(conflicto.asignaciones(), schema, ambito, contexto);
        Supplier<Object> where = condicion(conflicto.where(), ambito, contexto);
        Consumer<List<Object>> checks = checks(schema);

        return new Conflictos(schema, storage, indices, new HashSet<>(), (otra, nueva) -> {

            actual.fila = otra.fila().getValores();
            excluida.fila = nueva;

            if (where.get() != Boolean.TRUE) {
                return null;
            }

            List<Object> cambiada = new ArrayList<>(actual.fila);
            cambios.forEach((k, valor) -> cambiada.set(k, valor.get()));

            disparar(true, Privilege.UPDATE, schema, otra.fila().getValores(), cambiada, contexto);
            checks.accept(cambiada);
            storage.actualizar(schema, List.of(otra), List.of(cambiada));
            comprobarForaneas(schema, List.of(cambiada));
            alQuitar(schema, List.of(otra), false, contexto);
            disparar(false, Privilege.UPDATE, schema, otra.fila().getValores(), cambiada, contexto);

            return cambiada;
        });
    }

    private Map<Integer, Supplier<Object>> cambios(
            Map<String, Expression> asignaciones, TableSchema schema, Ambito ambito, Contexto contexto
    ) {

        Map<Integer, Supplier<Object>> cambios = new TreeMap<>();

        asignaciones.forEach((columna, expresion) -> {
            int k = schema.indiceColumna(columna);
            Column destino = schema.getColumnas().get(k);
            Compilada compilada = deducir(compilar(expresion, ambito, contexto), expresion, destino.getTipo());
            comprobarTipo(destino, compilada.tipo());
            cambios.put(k, () -> asignable(destino, compilada.valor().get()));
        });

        return cambios;
    }

    // null si sobran valores: fallará al repartirlos
    private static Column columnaDe(Insert insert, TableSchema schema, int k) {

        if (insert.getColumnas().isEmpty()) {
            return k < schema.getColumnas().size() ? schema.getColumnas().get(k) : null;
        }

        return k < insert.getColumnas().size()
                ? schema.getColumnas().get(schema.indiceColumna(insert.getColumnas().get(k))) : null;
    }

    private Supplier<Object> valor(Expression expresion, TableSchema schema, Column destino, Ambito ambito, Contexto contexto) {

        if (expresion == Insert.POR_DEFECTO && destino != null) {
            return destino.getDefecto() == null ? () -> null : defecto(schema, destino).valor();
        }

        return deducir(compilar(expresion, ambito, contexto), expresion, destino == null ? null : destino.getTipo()).valor();
    }

    private List<List<Object>> valores(Insert insert, TableSchema schema, Contexto contexto) {

        if (insert.getSelect() != null) {
            return compilar(insert.getSelect(), contexto.ambito(), contexto).filas().stream().map(Row::getValores).toList();
        }

        Ambito ambito = new Ambito(contexto.ambito());

        return insert.getValores().stream()
                .map(fila -> {

                    List<Supplier<Object>> expresiones = new ArrayList<>();

                    for (int k = 0; k < fila.size(); k++) {
                        expresiones.add(valor(fila.get(k), schema, columnaDe(insert, schema, k), ambito, contexto));
                    }

                    return calcular(expresiones);
                })
                .toList();
    }

    // Se calcula con los permisos del dueño de la tabla, que es quien lo escribió: quien inserta no necesita
    // permiso sobre la secuencia, ni presta los suyos
    private Compilada defecto(TableSchema schema, Column columna) {
        return compilar(new Parser(Lexer.analizar(columna.getDefecto())).parseDefault(), new Ambito(null),
                new Contexto(List.of(catalog.usuarioDueno(schema)), false, 0, null, null, null));
    }

    // Al crear la tabla: así el error no aparece en el primer INSERT
    void comprobarDefecto(TableSchema schema, Column columna) {

        Expression expresion = new Parser(Lexer.analizar(columna.getDefecto())).parseDefault();

        if (!esConstante(expresion)) {
            throw new IllegalArgumentException(
                    "El DEFAULT de " + columna.getNombre() + " solo admite valores y funciones del sistema");
        }

        Compilada compilada = defecto(schema, columna);

        comprobarTipo(columna, compilada.tipo());

        if (expresion instanceof Expression.Literal) {
            asignable(columna, compilada.valor().get());
        }
    }

    // Lanza si una fila no cumple un CHECK. Como en PostgreSQL, un resultado NULL se admite
    Consumer<List<Object>> checks(TableSchema schema) {

        if (schema.getChecks().isEmpty()) {
            return fila -> { };
        }

        Ambito.Fuente fuente = new Ambito.Fuente(schema.getTableName(), schema.getColumnas());
        Map<Check, Supplier<Object>> condiciones = new LinkedHashMap<>();
        schema.getChecks().forEach(check -> condiciones.put(check, compilar(check, fuente).valor()));

        return fila -> {
            fuente.fila = fila;
            condiciones.forEach((check, condicion) -> {
                if (Boolean.FALSE.equals(condicion.get())) {
                    throw new IllegalArgumentException("La fila no cumple el CHECK " + check.nombre() + " de "
                            + schema.getTableName() + ": " + check.expresion());
                }
            });
        };
    }

    // Solo usa la fila y funciones del sistema, así que no necesita permisos
    private Compilada compilar(Check check, Ambito.Fuente fuente) {
        Ambito ambito = new Ambito(null);
        ambito.agregar(fuente);
        return compilar(new Parser(Lexer.analizar(check.expresion())).parseCheck(), ambito,
                new Contexto(List.of(User.SISTEMA), true, 0, null, null, null));
    }

    void comprobarCheck(TableSchema schema, Check check) {

        if (!esDeLaFila(new Parser(Lexer.analizar(check.expresion())).parseCheck())) {
            throw new IllegalArgumentException(
                    "Un CHECK solo admite columnas de su tabla, valores y funciones del sistema: " + check.expresion());
        }

        String tipo = compilar(check, new Ambito.Fuente(schema.getTableName(), schema.getColumnas())).tipo();

        if (!"BOOL".equals(tipo)) {
            throw new IllegalArgumentException("Un CHECK debe ser una condición: " + check.expresion());
        }
    }

    private static boolean esDeLaFila(Expression expresion) {
        return switch (expresion) {
            case Expression.Nombre nombre -> nombre.calificador() == null;
            case Expression.Binaria b -> esDeLaFila(b.izquierda()) && esDeLaFila(b.derecha());
            case Expression.Negacion negacion -> esDeLaFila(negacion.expresion());
            case Expression.EsNulo nulo -> esDeLaFila(nulo.expresion());
            case Expression.Conversion conversion -> esDeLaFila(conversion.expresion());
            case Expression.EnLista lista -> esDeLaFila(lista.expresion())
                    && lista.valores().stream().allMatch(Interprete::esDeLaFila);
            case Expression.Caso caso -> (caso.operando() == null || esDeLaFila(caso.operando()))
                    && caso.ramas().stream().allMatch(r -> esDeLaFila(r.cuando()) && esDeLaFila(r.entonces()))
                    && (caso.sino() == null || esDeLaFila(caso.sino()));
            case Expression.Llamada llamada -> Funciones.existe(llamada.nombre())
                    && !Funciones.tieneEfectos(llamada.nombre())
                    && llamada.argumentos().stream().allMatch(Interprete::esDeLaFila);
            default -> esConstante(expresion);
        };
    }

    // Pone el DEFAULT de una columna recién añadida, la última, en las filas que ya estaban
    void rellenar(TableSchema schema, Column columna) {

        Supplier<Object> valor = defecto(schema, columna).valor();
        List<StorageEngine.Ubicacion> filas = storage.recorrer(schema);
        List<List<Object>> nuevas = new ArrayList<>();

        for (StorageEngine.Ubicacion fila : filas) {
            comprobarTiempo();
            List<Object> valores = new ArrayList<>(fila.fila().getValores());
            valores.set(valores.size() - 1, asignable(columna, valor.get()));
            nuevas.add(valores);
        }

        storage.actualizar(schema, filas, nuevas);
    }

    // No depende de tablas ni de programas: se puede crear la tabla antes que ellos al importar
    private static boolean esConstante(Expression expresion) {
        return switch (expresion) {
            case Expression.Literal literal -> true;
            case Expression.Binaria b -> esConstante(b.izquierda()) && esConstante(b.derecha());
            case Expression.Negacion negacion -> esConstante(negacion.expresion());
            case Expression.Conversion conversion -> esConstante(conversion.expresion());
            case Expression.Llamada llamada -> Funciones.existe(llamada.nombre())
                    && llamada.argumentos().stream().allMatch(Interprete::esConstante);
            default -> false;
        };
    }

    // Las columnas que no se indican toman su DEFAULT, o NULL si no tienen
    private List<Object> repartir(TableSchema schema, List<String> columnas, List<Object> valores) {

        if (columnas.isEmpty()) {
            return new ArrayList<>(valores);
        }

        if (columnas.size() != valores.size()) {
            throw new IllegalArgumentException(
                    "Se indicaron " + columnas.size() + " columnas y " + valores.size() + " valores"
            );
        }

        List<Object> fila = new ArrayList<>(Collections.nCopies(schema.getColumnas().size(), null));
        Set<Integer> usadas = new HashSet<>();

        for (int i = 0; i < columnas.size(); i++) {

            int k = schema.indiceColumna(columnas.get(i));

            if (!usadas.add(k)) {
                throw new IllegalArgumentException("Columna repetida: " + columnas.get(i));
            }

            fila.set(k, valores.get(i));
        }

        for (int k = 0; k < fila.size(); k++) {
            if (!usadas.contains(k) && schema.getColumnas().get(k).getDefecto() != null) {
                fila.set(k, defecto(schema, schema.getColumnas().get(k)).valor().get());
            }
        }

        return fila;
    }

    // Con varias tablas se bloquean antes; con una, según salen
    private Select paraCambiar(Select select, Contexto contexto) {

        if (select.tablas().size() == 1) {
            return select;
        }

        bloquearFilas(select, contexto);
        return select.con((Select.Espera) null);
    }

    private void bloquearFilas(Select select, Contexto contexto) {
        select.tablas().forEach(tabla -> bloquearUnidas(select, tabla, contexto));
    }

    // Las filas de una de las tablas de un JOIN. La consulta da sus claves, y con ellas se encuentran
    private void bloquearUnidas(Select select, Select.Tabla tabla, Contexto contexto) {

        TableSchema schema = abrir(tabla.nombre(), Privilege.UPDATE, contexto);
        Index clave = schema.getIndices().stream().filter(Index::primario).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "FOR UPDATE con varias tablas necesita que " + tabla.nombre() + " tenga clave primaria"));
        String nombre = tabla.alias() == null ? tabla.nombre() : tabla.alias();
        List<Select.Columna> columnas = clave.columnas().stream().map(k -> new Select.Columna(
                new Expression.Nombre(nombre, schema.getColumnas().get(k).getNombre()), null)).toList();
        Select claves = new Select(true, columnas, select.tablas(), select.where(), List.of(), null, List.of(), List.of(), null, null);

        for (Row fila : compilar(claves, contexto.ambito(), contexto).filas()) {
            // En un LEFT JOIN puede no haber fila
            if (!fila.getValores().contains(null)) {
                storage.bloquear(buscarClave(schema, clave, fila.getValores(), false));
            }
        }
    }

    private List<List<Object>> actualizar(Update update, Contexto contexto) {

        TableSchema schema = abrir(update.getTableName(), Privilege.UPDATE, contexto);

        // Usar valores de la tabla los revela, igual que un SELECT
        if (update.getWhere() != null
                || !update.getAsignaciones().values().stream().allMatch(Expression.Literal.class::isInstance)) {
            abrir(update.getTableName(), Privilege.SELECT, contexto);
        }

        Ambito ambito = new Ambito(contexto.ambito());
        Ambito.Fuente fuente = new Ambito.Fuente(update.getTableName(), schema.getColumnas());
        ambito.agregar(fuente);

        Map<Integer, Supplier<Object>> cambios = cambios(update.getAsignaciones(), schema, ambito, contexto);

        // Calcular todas las filas antes de modificar la primera
        List<StorageEngine.Ubicacion> encontradas = buscar(schema, fuente, update.getWhere(), ambito, contexto);
        List<List<Object>> nuevas = new ArrayList<>();

        for (StorageEngine.Ubicacion ubicacion : encontradas) {

            fuente.fila = ubicacion.fila().getValores();

            List<Object> nueva = new ArrayList<>(fuente.fila);
            cambios.forEach((k, valor) -> nueva.set(k, valor.get()));
            nuevas.add(nueva);
        }

        Consumer<List<Object>> checks = checks(schema);

        bloquear(schema, () -> {

            for (int i = 0; i < nuevas.size(); i++) {
                disparar(true, Privilege.UPDATE, schema, encontradas.get(i).fila().getValores(), nuevas.get(i), contexto);
                checks.accept(nuevas.get(i));
            }

            storage.actualizar(schema, encontradas, nuevas);
            comprobarForaneas(schema, nuevas);
            alQuitar(schema, encontradas, false, contexto);

            for (int i = 0; i < nuevas.size(); i++) {
                disparar(false, Privilege.UPDATE, schema, encontradas.get(i).fila().getValores(), nuevas.get(i), contexto);
            }
        });

        return nuevas;
    }

    // Devuelve las filas eliminadas
    private List<List<Object>> eliminar(Delete delete, Contexto contexto) {

        TableSchema schema = abrir(delete.getTableName(), Privilege.DELETE, contexto);

        // El número de filas afectadas por un WHERE revela datos
        if (delete.getWhere() != null) {
            abrir(delete.getTableName(), Privilege.SELECT, contexto);
        }

        Ambito ambito = new Ambito(contexto.ambito());
        Ambito.Fuente fuente = new Ambito.Fuente(delete.getTableName(), schema.getColumnas());
        ambito.agregar(fuente);

        List<StorageEngine.Ubicacion> encontradas = buscar(schema, fuente, delete.getWhere(), ambito, contexto);

        eliminarFilas(schema, encontradas, contexto);

        return encontradas.stream().map(u -> u.fila().getValores()).toList();
    }

    private void eliminarFilas(TableSchema schema, List<StorageEngine.Ubicacion> filas, Contexto contexto) {
        bloquear(schema, () -> {

            for (StorageEngine.Ubicacion ubicacion : filas) {
                disparar(true, Privilege.DELETE, schema, ubicacion.fila().getValores(), null, contexto);
            }

            storage.eliminar(schema, filas);
            alQuitar(schema, filas, true, contexto);

            for (StorageEngine.Ubicacion ubicacion : filas) {
                disparar(false, Privilege.DELETE, schema, ubicacion.fila().getValores(), null, contexto);
            }
        });
    }

    // Cada clave foránea sin NULL debe existir en la tabla a la que apunta
    public void comprobarForaneas(TableSchema schema, List<List<Object>> filas) {

        for (ForeignKey foranea : schema.getForaneas()) {

            TableSchema padre = catalog.buscarTabla(foranea.tabla());
            Index indice = indiceDe(padre, foranea.referencias());

            for (List<Object> fila : filas) {

                List<Object> clave = StorageEngine.clave(foranea.columnas(), fila);

                if (!clave.contains(null) && buscarClave(padre, indice, clave, true).isEmpty()) {
                    throw new IllegalArgumentException(
                            "No existe " + clave + " en " + padre.getTableName() + " (clave foránea de "
                                    + schema.getTableName() + ")"
                    );
                }
            }
        }
    }

    // Tras quitar o cambiar filas, nadie debe seguir apuntando a claves que ya no existen
    private void alQuitar(
            TableSchema padre, List<StorageEngine.Ubicacion> viejas, boolean borradas, Contexto contexto
    ) {

        for (TableSchema hija : catalog.getSchemas().values()) {
            for (ForeignKey foranea : hija.getForaneas()) {

                if (!foranea.tabla().equals(padre.getTableName())) {
                    continue;
                }

                Index referida = indiceDe(padre, foranea.referencias());
                Index indice = indiceDe(hija, foranea.columnas());

                for (StorageEngine.Ubicacion vieja : viejas) {

                    List<Object> clave = StorageEngine.clave(foranea.referencias(), vieja.fila().getValores());

                    if (clave.contains(null) || !storage.buscar(padre, referida, clave).isEmpty()) {
                        continue;
                    }

                    List<StorageEngine.Ubicacion> huerfanas = buscarClave(hija, indice, clave, false);

                    if (huerfanas.isEmpty()) {
                        continue;
                    }

                    if (!borradas || !foranea.cascada()) {
                        throw new IllegalArgumentException(
                                hija.getTableName() + " tiene filas que usan " + clave + " de " + padre.getTableName()
                        );
                    }

                    if (hija != padre && enUso.contains(hija.getTableName())) {
                        throw new IllegalArgumentException(
                                "El borrado en cascada llega a " + hija.getTableName() + ", que se está modificando"
                        );
                    }

                    eliminarFilas(hija, huerfanas, contexto);
                }
            }
        }
    }

    // Una clave foránea puede unir INT con BIGINT, que en el índice se escriben distinto
    // referencia: la fila encontrada no se debe borrar hasta que termine esta transacción
    private List<StorageEngine.Ubicacion> buscarClave(
            TableSchema schema, Index indice, List<Object> clave, boolean referencia
    ) {

        List<Object> buscada = new ArrayList<>();

        for (int k = 0; k < clave.size(); k++) {

            Object valor = clave.get(k);
            String tipo = schema.getColumnas().get(indice.columnas().get(k)).getTipo();

            if (valor instanceof Integer i && tipo.equals("BIGINT")) {
                valor = i.longValue();
            } else if (valor instanceof Long n && tipo.equals("INT")) {
                if (n != n.intValue()) {
                    return List.of();
                }
                valor = n.intValue();
            }

            buscada.add(valor);
        }

        if (referencia) {
            storage.bloquearReferencia(indice, buscada);
        }

        return storage.buscar(schema, indice, buscada);
    }

    // Existe siempre: se crea junto con la clave foránea
    private static Index indiceDe(TableSchema schema, List<Integer> columnas) {
        return schema.getIndices().stream()
                .filter(i -> i.ruta() == null && i.columnas().equals(columnas))
                .max(Comparator.comparing(Index::unico))
                .orElseThrow(() -> new IllegalStateException("Falta un índice en " + schema.getTableName()));
    }

    // Las filas que cumplían un WHERE en una foto de la base, por páginas y en orden
    public record Adelanto(Expression where, LinkedHashMap<Integer, List<StorageEngine.Ubicacion>> filas) {
    }

    // Busca las filas de un UPDATE o DELETE en una foto, sin hacer esperar a quien escribe. Al ejecutarlo solo habrá que
    // volver a mirar las páginas que cambiaron. null si no compensa o el WHERE depende de algo más que de la fila
    public Adelanto adelantar(Statement stmt, User usuario, ZoneId zona) {

        Expression where = stmt instanceof Update u ? u.getWhere() : stmt instanceof Delete d ? d.getWhere() : null;

        if (where == null || !dependeSoloDeLaFila(where)) {
            return null;
        }

        empezar(zona);

        String tabla = stmt instanceof Update u ? u.getTableName() : ((Delete) stmt).getTableName();
        Contexto contexto = new Contexto(List.of(usuario), false, 0, null, null, null);
        TableSchema schema = abrir(tabla, stmt instanceof Update ? Privilege.UPDATE : Privilege.DELETE, contexto);
        abrir(tabla, Privilege.SELECT, contexto);

        if (storage.estimarFilas(schema) < MIN_ADELANTO) {
            return null;
        }

        Ambito ambito = new Ambito(null);
        Ambito.Fuente fuente = new Ambito.Fuente(tabla, schema.getColumnas());
        ambito.agregar(fuente);
        Planificador.Plan plan = planear(schema, fuente, where, ambito, contexto);

        if (!plan.entera()) {
            return null;
        }

        LinkedHashMap<Integer, List<StorageEngine.Ubicacion>> filas = new LinkedHashMap<>();

        for (int id = schema.getFirstPageId(); id != -1; id = storage.paginaSiguiente(id)) {
            filas.put(id, queCumplen(storage.filasDePagina(schema, id), fuente, plan));
        }

        return new Adelanto(where, filas);
    }

    // cambiada dice si una página ya no es la de la foto. adelanto es null si no lo hay
    public void setAdelanto(Adelanto adelanto, IntPredicate cambiada) {
        this.adelanto = adelanto;
        this.cambiada = cambiada;
    }

    private static boolean dependeSoloDeLaFila(Expression expresion) {
        return switch (expresion) {
            case Expression.Literal literal -> true;
            case Expression.Nombre nombre -> true;
            case Expression.Binaria b -> dependeSoloDeLaFila(b.izquierda()) && dependeSoloDeLaFila(b.derecha());
            case Expression.Negacion negacion -> dependeSoloDeLaFila(negacion.expresion());
            case Expression.EsNulo esNulo -> dependeSoloDeLaFila(esNulo.expresion());
            case Expression.Conversion conversion -> dependeSoloDeLaFila(conversion.expresion());
            case Expression.EnLista l -> dependeSoloDeLaFila(l.expresion())
                    && l.valores().stream().allMatch(Interprete::dependeSoloDeLaFila);
            case Expression.Entre e -> dependeSoloDeLaFila(e.expresion()) && dependeSoloDeLaFila(e.desde())
                    && dependeSoloDeLaFila(e.hasta());
            case Expression.Llamada llamada -> Funciones.existe(llamada.nombre())
                    && !Funciones.tieneEfectos(llamada.nombre())
                    && llamada.argumentos().stream().allMatch(Interprete::dependeSoloDeLaFila);
            default -> false;
        };
    }

    private Planificador.Plan planear(
            TableSchema schema, Ambito.Fuente fuente, Expression where, Ambito ambito, Contexto contexto
    ) {
        return planificador.planificar(
                List.of(new Planificador.Tabla(fuente, schema, false, false, List.of())),
                filtros(where, ambito, contexto), false, null, List.of(), false
        );
    }

    private List<StorageEngine.Ubicacion> queCumplen(
            Iterable<StorageEngine.Ubicacion> filas, Ambito.Fuente fuente, Planificador.Plan plan
    ) {

        List<StorageEngine.Ubicacion> encontradas = new ArrayList<>();

        for (StorageEngine.Ubicacion ubicacion : filas) {

            comprobarTiempo();
            fuente.fila = ubicacion.fila().getValores();

            if (cumplen(plan.niveles().get(0).despues())) {
                encontradas.add(ubicacion);
            }
        }

        return encontradas;
    }

    private List<StorageEngine.Ubicacion> buscar(
            TableSchema schema, Ambito.Fuente fuente, Expression where, Ambito ambito, Contexto contexto
    ) {

        Planificador.Plan plan = planear(schema, fuente, where, ambito, contexto);

        // Un trigger tiene su propio WHERE
        if (adelanto == null || adelanto.where() != where) {
            return queCumplen(plan.niveles().get(0).acceso().get(), fuente, plan);
        }

        List<StorageEngine.Ubicacion> encontradas = new ArrayList<>();
        int ultima = -1;

        for (Map.Entry<Integer, List<StorageEngine.Ubicacion>> pagina : adelanto.filas().entrySet()) {
            ultima = pagina.getKey();
            encontradas.addAll(!cambiada.test(ultima) ? pagina.getValue()
                    : queCumplen(storage.filasDePagina(schema, ultima), fuente, plan));
        }

        // Las que se añadieron después de la foto
        for (int id = storage.paginaSiguiente(ultima); id != -1; id = storage.paginaSiguiente(id)) {
            encontradas.addAll(queCumplen(storage.filasDePagina(schema, id), fuente, plan));
        }

        return encontradas;
    }

    private void bloquear(TableSchema schema, Runnable cambios) {

        // Un borrado en cascada puede volver a la misma tabla: la libera quien la bloqueó
        boolean bloqueada = enUso.add(schema.getTableName());

        try {
            cambios.run();
        } finally {
            if (bloqueada) {
                enUso.remove(schema.getTableName());
            }
        }
    }

    // Un BEFORE puede cambiar los valores de nueva
    private void disparar(
            boolean antes, Privilege evento, TableSchema schema, List<Object> vieja, List<Object> nueva, Contexto contexto
    ) {

        for (CreateObject.CreateTrigger trigger : rutinas.triggers(schema.getTableName(), antes, evento)) {

            Ambito ambito = Ambito.dePrograma();

            if (vieja != null) {
                Ambito.Fuente fuente = new Ambito.Fuente("OLD", schema.getColumnas());
                fuente.fila = vieja;
                ambito.agregar(fuente);
            }

            if (nueva != null) {
                Ambito.Fuente fuente = new Ambito.Fuente("NEW", schema.getColumnas());
                fuente.fila = nueva;
                ambito.agregar(fuente);
            }

            // Actúa con los permisos de su dueño, no con los de quien modifica la tabla
            Contexto interno = new Contexto(
                    List.of(catalog.usuarioDueno(trigger.nombre())), false, siguienteNivel(contexto), null, ambito, null
            );

            ejecutarBloque(trigger.cuerpo(), interno, antes);
        }
    }

    // =====================================
    // PROGRAMAS
    // =====================================

    private static int siguienteNivel(Contexto contexto) {

        if (contexto.profundidad() >= MAX_LLAMADAS) {
            throw new IllegalArgumentException("Se superaron las " + MAX_LLAMADAS + " llamadas anidadas");
        }

        return contexto.profundidad() + 1;
    }

    private void llamar(Call call, Contexto contexto) {

        if (contexto.soloLectura()) {
            throw new IllegalArgumentException("Una función no puede llamar a procedimientos");
        }

        Routine rutina = rutinas.buscar(call.nombre(), contexto.paquete());

        if (rutina.esFuncion()) {
            throw new IllegalArgumentException(call.nombre() + " es una función: úsala en un SELECT");
        }

        Ambito ambito = new Ambito(contexto.ambito());
        List<Supplier<Object>> argumentos = new ArrayList<>();
        Map<String, Ambito.Referencia> destinos = new LinkedHashMap<>();

        for (int k = 0; k < call.argumentos().size(); k++) {

            Expression argumento = call.argumentos().get(k);
            String parametro = k < rutina.parametros().size() ? rutina.parametros().get(k).getNombre() : "";

            if (!rutina.deSalida().contains(parametro)) {
                argumentos.add(compilar(argumento, ambito, contexto).valor());
                continue;
            }

            // Fuera de un programa no hay variables: se pasa NULL y el valor se muestra
            if (contexto.ambito() == null && argumento.equals(new Expression.Literal(null))) {
                destinos.put(parametro, null);
            } else if (argumento instanceof Expression.Nombre nombre && ambito.resolver(nombre).variable() != null) {
                destinos.put(parametro, ambito.resolver(nombre));
            } else {
                throw new IllegalArgumentException("El parámetro OUT " + parametro + " necesita "
                        + (contexto.ambito() == null ? "NULL" : "una variable"));
            }

            argumentos.add(() -> null);
        }

        Ambito interior = invocar(rutina, calcular(argumentos), contexto).ambito();

        destinos.forEach((parametro, destino) -> {

            Object valor = interior.resolver(new Expression.Nombre(null, parametro)).leer();

            if (destino == null) {
                contexto.salida().add(QueryResult.encabezado(List.of(new Column(parametro, "TEXT")))
                        + QueryResult.fila(new Row(Collections.singletonList(valor)), zona));
            } else {
                destino.variable().valor = asignable(destino.columna(), valor);
            }
        });
    }

    // Valor que devolvió una rutina, y sus variables al terminar
    private record Llamado(Object valor, Ambito ambito) {
    }

    private Llamado invocar(Routine rutina, List<Object> argumentos, Contexto contexto) {

        if (argumentos.size() != rutina.parametros().size()) {
            throw new IllegalArgumentException(
                    rutina.nombre() + " espera " + rutina.parametros().size()
                            + " argumentos y recibió " + argumentos.size()
            );
        }

        List<User> usuarios = new ArrayList<>(contexto.usuarios());
        User dueno = rutinas.dueno(rutina);

        // Con EXECUTE basta el permiso del dueño
        usuarios.removeIf(u -> catalog.puedeEjecutar(u, rutina.paquete() == null ? rutina.nombre() : rutina.paquete()));

        if (!usuarios.contains(dueno)) {
            usuarios.add(dueno);
        }

        Ambito ambito = Ambito.dePrograma();

        for (int k = 0; k < argumentos.size(); k++) {
            ambito.declarar(rutina.parametros().get(k), asignable(rutina.parametros().get(k), argumentos.get(k)));
        }

        Retorno retorno = ejecutarBloque(rutina.cuerpo(), new Contexto(
                usuarios,
                contexto.soloLectura() || rutina.esFuncion(),
                siguienteNivel(contexto),
                rutina.paquete(),
                ambito,
                rutina.esFuncion() ? null : contexto.salida()
        ), false);

        if (!rutina.esFuncion()) {
            return new Llamado(null, ambito);
        }

        if (retorno == null) {
            throw new IllegalArgumentException("La función " + rutina.nombre() + " terminó sin RETURN");
        }

        Object valor = asignable(
                new Column("de retorno de " + rutina.nombre(), rutina.tipoRetorno()), retorno.valor());

        return new Llamado(valor, ambito);
    }

    private int limite(Expression expresion, Contexto contexto) {

        if (evaluar(expresion, contexto) instanceof Integer valor) {
            return valor;
        }

        throw new IllegalArgumentException("Los límites de FOR deben ser INT y no NULL");
    }

    // Devuelve null si llega al final sin encontrar un RETURN
    private Retorno ejecutarBloque(List<Statement> cuerpo, Contexto contexto, boolean puedeCambiarNew) {

        Retorno retorno = ejecutarInstrucciones(cuerpo, contexto, puedeCambiarNew);

        // Las variables viven en su bloque: así un DECLARE dentro de un WHILE se puede repetir
        for (Statement stmt : cuerpo) {
            if (stmt instanceof Control.Declare declare) {
                contexto.ambito().quitar(declare.nombre());
            } else if (stmt instanceof Control.DeclareCursor cursor) {
                contexto.ambito().quitar(cursor.nombre());
            }
        }

        return retorno;
    }

    private Retorno ejecutarInstrucciones(List<Statement> cuerpo, Contexto contexto, boolean puedeCambiarNew) {

        for (Statement stmt : cuerpo) {

            Retorno retorno = null;

            comprobarTiempo();

            switch (stmt) {

                case Control.Declare declare -> {
                    Column columna = new Column(declare.nombre(), declare.tipo());
                    contexto.ambito().declarar(columna, asignable(columna, evaluar(declare.valor(), contexto)));
                }

                case Control.Assign assign -> asignar(
                        assign.destino(), evaluar(assign.valor(), contexto), contexto, puedeCambiarNew
                );

                case Control.For recorrido -> {

                    Consulta consulta = compilar(recorrido.select(), contexto.ambito(), contexto);
                    Ambito.Fuente fila = new Ambito.Fuente(recorrido.fila(), consulta.columnas());

                    // Se leen antes de empezar: el cuerpo puede modificar las mismas tablas
                    List<Row> filas = consulta.filas();

                    contexto.ambito().agregar(fila);

                    for (int i = 0; i < filas.size() && retorno == null; i++) {
                        fila.fila = filas.get(i).getValores();
                        retorno = ejecutarBloque(recorrido.cuerpo(), contexto, puedeCambiarNew);
                    }

                    contexto.ambito().fuentes.remove(fila);
                }

                case Control.ForRango rango -> {

                    int hasta = limite(rango.hasta(), contexto);

                    // long: hasta puede ser el mayor INT
                    for (long i = limite(rango.desde(), contexto); i <= hasta && retorno == null; i++) {
                        comprobarTiempo();
                        contexto.ambito().declarar(new Column(rango.variable(), "INT"), (int) i);
                        retorno = ejecutarBloque(rango.cuerpo(), contexto, puedeCambiarNew);
                        contexto.ambito().quitar(rango.variable());
                    }
                }

                case Control.DeclareCursor cursor -> contexto.ambito().declararCursor(cursor.nombre(), cursor.select());

                case Control.Open open -> {

                    Ambito.Cursor cursor = contexto.ambito().cursor(open.cursor());

                    if (cursor.abierto != null) {
                        throw new IllegalArgumentException("El cursor " + open.cursor() + " ya está abierto");
                    }

                    cursor.abierto = compilar(cursor.select, contexto.ambito(), contexto).filas().iterator();
                    contexto.ambito().indicarEncontrado(true);
                }

                case Control.Fetch fetch -> avanzar(fetch, contexto, puedeCambiarNew);

                case Control.Close close -> cursorAbierto(close.cursor(), contexto).abierto = null;

                case Control.If si -> retorno = ejecutarBloque(
                        cumple(si.condicion(), contexto) ? si.si() : si.no(), contexto, puedeCambiarNew
                );

                case Control.While mientras -> {
                    while (retorno == null && cumple(mientras.condicion(), contexto)) {
                        comprobarTiempo();
                        retorno = ejecutarBloque(mientras.cuerpo(), contexto, puedeCambiarNew);
                    }
                }

                case Control.Return devolver -> retorno = new Retorno(
                        devolver.valor() == null ? null : evaluar(devolver.valor(), contexto)
                );

                case Control.Raise raise ->
                        throw new IllegalArgumentException(String.valueOf(evaluar(raise.mensaje(), contexto)));

                case Select select -> {
                    if (contexto.salida() == null) {
                        throw new IllegalArgumentException(
                                "Un SELECT suelto solo se puede usar en procedimientos. Usa SET variable = (SELECT ...)"
                        );
                    }
                    contexto.salida().add(consultar(select, contexto));
                }

                case Insert insert -> insertar(insert, contexto);

                case Update update -> actualizar(update, contexto);

                case Delete delete -> eliminar(delete, contexto);

                case Call call -> llamar(call, contexto);

                default -> throw new IllegalArgumentException("Instrucción no permitida en un programa");
            }

            if (retorno != null) {
                return retorno;
            }
        }

        return null;
    }

    private static Ambito.Cursor cursorAbierto(String nombre, Contexto contexto) {

        Ambito.Cursor cursor = contexto.ambito().cursor(nombre);

        if (cursor.abierto == null) {
            throw new IllegalArgumentException("El cursor " + nombre + " no está abierto");
        }

        return cursor;
    }

    // Al acabarse las filas, FOUND pasa a ser falso y las variables no cambian
    private void avanzar(Control.Fetch fetch, Contexto contexto, boolean puedeCambiarNew) {

        Ambito.Cursor cursor = cursorAbierto(fetch.cursor(), contexto);
        boolean hay = cursor.abierto.hasNext();

        contexto.ambito().indicarEncontrado(hay);

        if (!hay) {
            return;
        }

        List<Object> fila = cursor.abierto.next().getValores();

        if (fila.size() != fetch.destinos().size()) {
            throw new IllegalArgumentException(
                    "El cursor devuelve " + fila.size() + " columnas y FETCH indica " + fetch.destinos().size()
            );
        }

        for (int k = 0; k < fila.size(); k++) {
            asignar(fetch.destinos().get(k), fila.get(k), contexto, puedeCambiarNew);
        }
    }

    private void asignar(Expression.Nombre nombre, Object valor, Contexto contexto, boolean puedeCambiarNew) {

        Ambito.Referencia destino = contexto.ambito().resolver(nombre);

        if (destino.columna() == Ambito.ENCONTRADO) {
            throw new IllegalArgumentException("No se puede cambiar " + nombre.nombre());
        }

        Object nuevo = asignable(destino.columna(), valor);

        if (destino.variable() != null) {
            destino.variable().valor = nuevo;
        } else if (puedeCambiarNew && destino.fuente().alias.equals("NEW")) {
            destino.fuente().fila.set(destino.indice(), nuevo);
        } else {
            throw new IllegalArgumentException("Solo se puede cambiar NEW, y en un trigger BEFORE");
        }
    }

    private Object evaluar(Expression expresion, Contexto contexto) {
        return compilar(expresion, new Ambito(contexto.ambito()), contexto).valor().get();
    }

    private boolean cumple(Expression expresion, Contexto contexto) {
        return condicion(expresion, new Ambito(contexto.ambito()), contexto).get() == Boolean.TRUE;
    }

    // =====================================
    // EXPRESIONES
    // =====================================

    // Sin condición, siempre se cumple
    private Supplier<Object> condicion(Expression expresion, Ambito ambito, Contexto contexto) {
        return expresion == null ? () -> true : logica(compilar(expresion, ambito, contexto));
    }

    private static Supplier<Object> logica(Compilada compilada) {

        if (compilada.tipo() != null && !compilada.tipo().equals("BOOL")) {
            throw new IllegalArgumentException("Se esperaba una condición y se encontró " + compilada.tipo());
        }

        return compilada.valor();
    }

    // Resuelve nombres y tipos una sola vez; el resultado se puede calcular para cada fila
    private Compilada compilar(Expression expresion, Ambito ambito, Contexto contexto) {

        // Una expresión del GROUP BY se puede repetir entera en el SELECT aunque use otras columnas
        if (agrupacion != null && agrupacion.ambito() == ambito && ambito.agrupadas != null
                && agrupacion.claves().contains(expresion)) {
            return sinAgrupar(expresion, ambito, contexto);
        }

        return switch (expresion) {

            case Expression.Literal literal -> new Compilada(
                    Tipos.de(literal.valor()), literal::valor
            );

            case Expression.Conversion conversion -> {
                Supplier<Object> valor = compilar(conversion.expresion(), ambito, contexto).valor();
                // Un valor escrito en la consulta se convierte una sola vez
                Object fijo = conversion.expresion() instanceof Expression.Literal
                        ? Tipos.convertir(valor.get(), conversion.tipo(), zona) : null;
                yield new Compilada(Tipos.base(conversion.tipo()), fijo != null ? () -> fijo
                        : () -> Tipos.convertir(valor.get(), conversion.tipo(), zona));
            }

            case Expression.Nombre nombre -> {
                Ambito.Referencia referencia = ambito.resolver(nombre);
                yield new Compilada(referencia.columna().getTipo(), referencia::leer);
            }

            case Expression.Binaria binaria -> compilarBinaria(
                    binaria.operador(),
                    binaria.izquierda(), compilar(binaria.izquierda(), ambito, contexto),
                    binaria.derecha(), compilar(binaria.derecha(), ambito, contexto)
            );

            case Expression.Negacion negacion -> {
                Supplier<Object> valor = logica(compilar(negacion.expresion(), ambito, contexto));
                yield new Compilada("BOOL", () -> {
                    Object v = valor.get();
                    return v == null ? null : v == Boolean.FALSE;
                });
            }

            case Expression.EsNulo esNulo -> {
                Supplier<Object> valor = compilar(esNulo.expresion(), ambito, contexto).valor();
                yield new Compilada("BOOL", () -> valor.get() == null);
            }

            case Expression.Agregado agregado -> {

                if (agrupacion == null || agrupacion.ambito() != ambito || ambito.agrupadas == null) {
                    throw new IllegalArgumentException(agregado.funcion() + " no se puede usar aquí");
                }

                Compilada argumento = agregado.argumento() == null
                        ? new Compilada("INT", () -> 1)
                        : sinAgrupar(agregado.argumento(), ambito, contexto);

                Acumulador acumulador = acumulador(agregado, argumento, ambito, contexto);
                agrupacion.acumuladores().add(acumulador);

                yield new Compilada(
                        tipoAgregado(agregado, argumento.tipo()), () -> acumulador.actual.resultado(agregado.funcion()));
            }

            case Expression.Ventana ventana -> compilarVentana(ventana, ambito, contexto);

            case Expression.Entre entre -> {

                Compilada buscado = compilar(entre.expresion(), ambito, contexto);
                Object[] actual = new Object[1];
                Compilada leido = new Compilada(buscado.tipo(), () -> actual[0]);

                Supplier<Object> dentro = compilarBinaria("AND",
                        null, compilarBinaria(">=", entre.expresion(), leido, entre.desde(), compilar(entre.desde(), ambito, contexto)),
                        null, compilarBinaria("<=", entre.expresion(), leido, entre.hasta(), compilar(entre.hasta(), ambito, contexto))
                ).valor();

                yield new Compilada("BOOL", () -> {
                    actual[0] = buscado.valor().get();
                    return dentro.get();
                });
            }

            case Expression.Caso caso -> compilarCaso(caso, ambito, contexto);

            case Expression.Llamada llamada -> compilarLlamada(llamada, ambito, contexto);

            case Expression.Subconsulta subconsulta -> {

                Consulta consulta = compilarSubconsulta(subconsulta.select(), ambito, contexto, true);

                yield new Compilada(consulta.columnas().get(0).getTipo(), () -> {

                    List<Row> filas = consulta.filas();

                    if (filas.size() > 1) {
                        throw new IllegalArgumentException("La subconsulta devolvió más de una fila");
                    }

                    return filas.isEmpty() ? null : filas.get(0).getValores().get(0);
                });
            }

            case Expression.Existe existe -> {
                Consulta consulta = compilarSubconsulta(existe.select(), ambito, contexto, false);
                yield new Compilada("BOOL", () -> existe(consulta));
            }

            case Expression.EnLista enLista -> {

                Compilada buscado = compilar(enLista.expresion(), ambito, contexto);
                List<Compilada> partes = new ArrayList<>();
                String tipo = buscado.tipo();

                for (Expression valor : enLista.valores()) {
                    Compilada compilada = adaptar(compilar(valor, ambito, contexto), valor, buscado.tipo());
                    comprobarComparables(buscado.tipo(), compilada.tipo());
                    partes.add(compilada);
                    tipo = Tipos.esNumerico(compilada.tipo()) ? Tipos.comun(tipo, compilada.tipo()) : tipo;
                }

                String comun = tipo;
                List<Supplier<Object>> valores = partes.stream().map(p -> llave(p.valor(), comun)).toList();
                Supplier<Object> valor = llave(buscado.valor(), comun);

                yield new Compilada("BOOL", () -> contiene(new HashSet<>(calcular(valores)), valor.get()));
            }

            case Expression.EnSubconsulta enSubconsulta -> {

                Compilada buscado = compilar(enSubconsulta.expresion(), ambito, contexto);
                Consulta consulta = compilarSubconsulta(enSubconsulta.select(), ambito, contexto, true);

                String otro = consulta.columnas().get(0).getTipo();
                comprobarComparables(buscado.tipo(), otro);

                String comun = Tipos.esNumerico(otro) ? Tipos.comun(buscado.tipo(), otro) : otro;
                Supplier<Object> valor = llave(buscado.valor(), comun);

                Supplier<Set<Object>> valores = () -> {
                    Set<Object> encontrados = new HashSet<>();
                    consulta.recorrido().accept(fila -> encontrados.add(
                            llave(() -> fila.getValores().get(0), comun).get()) || true);
                    return encontrados;
                };

                // Si no depende de la fila de fuera, el conjunto se calcula una sola vez
                Supplier<Set<Object>> conjunto = consulta.recorrido() instanceof Repetible ? new Supplier<>() {

                    private Set<Object> calculado;

                    @Override
                    public Set<Object> get() {
                        calculado = calculado == null ? valores.get() : calculado;
                        return calculado;
                    }
                } : valores;

                yield new Compilada("BOOL", () -> contiene(conjunto.get(), valor.get()));
            }
        };
    }

    private static String tipoAgregado(Expression.Agregado agregado, String argumento) {

        boolean numerica = agregado.funcion().equals("SUM") || agregado.funcion().equals("AVG");

        if (numerica && argumento != null && !Tipos.esNumerico(argumento)) {
            throw new IllegalArgumentException(agregado.funcion() + " necesita valores numéricos");
        }

        if (agregado.funcion().equals("STRING_AGG")) {
            return "TEXT";
        }

        return agregado.funcion().equals("COUNT") || numerica && argumento == null
                ? "INT" : numerica && "BIGINT".equals(argumento) ? "DECIMAL" : argumento;
    }

    // El separador y el orden de STRING_AGG también se calculan fila a fila
    private Acumulador acumulador(Expression.Agregado agregado, Compilada argumento, Ambito ambito, Contexto contexto) {

        if (!agregado.funcion().equals("STRING_AGG")) {
            return new Acumulador(agregado.distinto(), argumento.valor(), null);
        }

        Compilada separador = sinAgrupar(agregado.separador(), ambito, contexto);

        if (argumento.tipo() != null && !argumento.tipo().equals("TEXT")
                || separador.tipo() != null && !separador.tipo().equals("TEXT")) {
            throw new IllegalArgumentException("STRING_AGG necesita textos: usa CAST(valor AS TEXT)");
        }

        List<Supplier<Object>> claves = agregado.orden().stream()
                .map(o -> sinAgrupar(o.expresion(), ambito, contexto).valor()).toList();

        return new Acumulador(agregado.distinto(), () -> argumento.valor().get() instanceof String texto
                ? new Fragmento(texto, (String) separador.valor().get(), calcular(claves)) : null,
                agregado.orden().isEmpty() ? null : comparador(agregado.orden()));
    }

    private Compilada compilarVentana(Expression.Ventana ventana, Ambito ambito, Contexto contexto) {

        List<Ventana> destino = ventanas;

        if (destino == null) {
            throw new IllegalArgumentException("OVER solo se puede usar en las columnas de un SELECT y en su ORDER BY");
        }

        // Dentro de una no cabe otra
        ventanas = null;

        List<Supplier<Object>> particion = ventana.particion().stream().map(e -> compilar(e, ambito, contexto).valor()).toList();
        List<Supplier<Object>> claves = ventana.orden().stream().map(o -> compilar(o.expresion(), ambito, contexto).valor()).toList();
        List<Compilada> argumentos = argumentos(ventana.funcion()).stream().map(e -> compilar(e, ambito, contexto)).toList();

        String tipo;
        List<Supplier<Object>> valores = argumentos.stream().map(Compilada::valor).toList();
        BiConsumer<Ventana, List<Integer>> calculo;

        if (ventana.funcion() instanceof Expression.Agregado agregado) {

            Compilada argumento = argumentos.isEmpty() ? new Compilada("INT", () -> 1) : argumentos.get(0);
            Acumulador acumulador = acumulador(agregado, argumento, ambito, contexto);

            tipo = tipoAgregado(agregado, argumento.tipo());
            valores = List.of(acumulador.argumento);

            // Con ORDER BY, hasta la fila actual y las que empatan con ella; sin él empatan todas
            calculo = (v, filas) -> {

                Estado estado = acumulador.nuevo();

                for (int desde = 0, hasta; desde < filas.size(); desde = hasta) {

                    for (hasta = desde; hasta < filas.size() && v.empatan(filas.get(desde), filas.get(hasta)); hasta++) {
                        estado.agregar(v.valores.get(filas.get(hasta)).get(0));
                    }

                    Object resultado = estado.resultado(agregado.funcion());
                    filas.subList(desde, hasta).forEach(f -> v.resultados[f] = resultado);
                }
            };

        } else {

            String nombre = ((Expression.Llamada) ventana.funcion()).nombre().toUpperCase(Locale.ROOT);
            int cantidad = argumentos.size();

            boolean correcta = switch (nombre) {
                case "ROW_NUMBER", "RANK", "DENSE_RANK" -> cantidad == 0;
                case "FIRST_VALUE", "LAST_VALUE" -> cantidad == 1;
                case "LAG", "LEAD" -> cantidad >= 1 && cantidad <= 3
                        && (cantidad == 1 || "INT".equals(argumentos.get(1).tipo()));
                default -> throw new IllegalArgumentException(nombre + " no se puede usar con OVER");
            };

            if (!correcta) {
                throw new IllegalArgumentException("Argumentos no válidos para " + nombre);
            }

            if (cantidad == 3) {
                comprobarComparables(argumentos.get(0).tipo(), argumentos.get(2).tipo());
            }

            tipo = cantidad == 0 ? "INT" : argumentos.get(0).tipo();

            calculo = (v, filas) -> {

                int puesto = 0;
                int distintos = 0;

                for (int i = 0; i < filas.size(); i++) {

                    int fila = filas.get(i);
                    List<Object> propios = v.valores.get(fila);

                    if (i == 0 || !v.empatan(filas.get(i - 1), fila)) {
                        puesto = i + 1;
                        distintos++;
                    }

                    v.resultados[fila] = switch (nombre) {
                        case "ROW_NUMBER" -> i + 1;
                        case "RANK" -> puesto;
                        case "DENSE_RANK" -> distintos;
                        case "FIRST_VALUE" -> v.valores.get(filas.get(0)).get(0);
                        case "LAST_VALUE" -> {
                            int ultima = i;
                            while (ultima + 1 < filas.size() && v.empatan(fila, filas.get(ultima + 1))) {
                                ultima++;
                            }
                            yield v.valores.get(filas.get(ultima)).get(0);
                        }
                        default -> {
                            Object salto = propios.size() < 2 ? (Object) 1 : propios.get(1);
                            long otra = salto == null ? -1 : i + (nombre.equals("LAG") ? -1L : 1L) * (Integer) salto;
                            yield salto == null ? null
                                    : otra >= 0 && otra < filas.size() ? v.valores.get(filas.get((int) otra)).get(0)
                                    : propios.size() == 3 ? propios.get(2) : null;
                        }
                    };
                }
            };
        }

        Ventana nueva = new Ventana(particion, claves, comparador(ventana.orden()), valores, calculo);
        destino.add(nueva);
        ventanas = destino;

        return new Compilada(tipo, () -> nueva.resultados[nueva.actual]);
    }

    // Calcula cada argumento una vez como mucho, y COALESCE para en el primero que no es NULL
    private Compilada compilarNulos(Expression.Llamada llamada, Ambito ambito, Contexto contexto) {

        List<Expression> argumentos = llamada.argumentos();

        if (llamada.nombre().equalsIgnoreCase("COALESCE")) {

            if (argumentos.isEmpty()) {
                throw new IllegalArgumentException("COALESCE necesita algún argumento");
            }

            return unificar(argumentos, "COALESCE", ambito, contexto, valores -> () -> {

                for (Supplier<Object> valor : valores) {

                    Object encontrado = valor.get();

                    if (encontrado != null) {
                        return encontrado;
                    }
                }

                return null;
            });
        }

        if (argumentos.size() != 2) {
            throw new IllegalArgumentException("NULLIF necesita 2 argumentos");
        }

        Object[] actual = new Object[1];
        Compilada primero = compilar(argumentos.get(0), ambito, contexto);
        Supplier<Object> iguales = compilarBinaria("=", argumentos.get(0), new Compilada(primero.tipo(), () -> actual[0]),
                argumentos.get(1), compilar(argumentos.get(1), ambito, contexto)).valor();

        return new Compilada(primero.tipo(), () -> {
            actual[0] = primero.valor().get();
            return iguales.get() == Boolean.TRUE ? null : actual[0];
        });
    }

    // Varias expresiones de las que saldrá un solo valor: todas pasan al mismo tipo
    private Compilada unificar(
            List<Expression> expresiones, String donde, Ambito ambito, Contexto contexto,
            Function<List<Supplier<Object>>, Supplier<Object>> elegir
    ) {

        List<Compilada> resultados = new ArrayList<>(expresiones.stream().map(e -> compilar(e, ambito, contexto)).toList());

        // Un texto escrito toma el tipo de los demás, como al comparar
        String esperado = resultados.stream().map(Compilada::tipo)
                .filter(t -> t != null && !t.equals("TEXT")).findFirst().orElse(null);

        for (int k = 0; k < resultados.size(); k++) {
            resultados.set(k, adaptar(resultados.get(k), expresiones.get(k), esperado));
        }

        List<String> tipos = new ArrayList<>();
        resultados.forEach(r -> tipos.add(r.tipo()));
        String comun = tipoComun(tipos, donde);
        Supplier<Object> elegido = elegir.apply(resultados.stream().map(Compilada::valor).toList());

        return new Compilada(comun, comun != null && Tipos.esNumerico(comun)
                ? () -> Tipos.convertir(elegido.get(), comun, zona) : elegido);
    }

    private Compilada compilarCaso(Expression.Caso caso, Ambito ambito, Contexto contexto) {

        // El operando se calcula una vez, no en cada WHEN
        Object[] actual = new Object[1];
        Compilada operando = caso.operando() == null
                ? new Compilada("BOOL", () -> null) : compilar(caso.operando(), ambito, contexto);
        Compilada leido = new Compilada(operando.tipo(), () -> actual[0]);

        List<Supplier<Object>> condiciones = new ArrayList<>();
        List<Expression> expresiones = new ArrayList<>();

        for (Expression.Caso.Rama rama : caso.ramas()) {
            Compilada cuando = compilar(rama.cuando(), ambito, contexto);
            condiciones.add(logica(caso.operando() == null
                    ? cuando : compilarBinaria("=", caso.operando(), leido, rama.cuando(), cuando)));
            expresiones.add(rama.entonces());
        }

        expresiones.add(caso.sino());

        return unificar(expresiones, "CASE", ambito, contexto, resultados -> () -> {

            actual[0] = operando.valor().get();
            int k = 0;

            while (k < condiciones.size() && condiciones.get(k).get() != Boolean.TRUE) {
                k++;
            }

            return resultados.get(k).get();
        });
    }

    // Con acceso a todas las columnas: se calcula fila a fila, no por grupo
    private Compilada sinAgrupar(Expression expresion, Ambito ambito, Contexto contexto) {

        Set<Ambito.Referencia> agrupadas = ambito.agrupadas;
        ambito.agrupadas = null;

        try {
            return compilar(expresion, ambito, contexto);
        } finally {
            ambito.agrupadas = agrupadas;
        }
    }

    // Lo que se compara con equals: los números, todos del mismo tipo
    private Supplier<Object> llave(Supplier<Object> valor, String tipo) {
        return Tipos.esNumerico(tipo) ? () -> Tipos.llave(Tipos.convertir(valor.get(), tipo, zona)) : valor;
    }

    // Como en SQL: si no está pero hay algún NULL, no se sabe
    private static Object contiene(Set<Object> valores, Object buscado) {

        if (valores.isEmpty()) {
            return false;
        }

        if (buscado == null) {
            return null;
        }

        return valores.contains(buscado) ? Boolean.TRUE : valores.contains(null) ? null : Boolean.FALSE;
    }

    // Si no depende de la fila de fuera, solo se ejecuta una vez
    private Consulta compilarSubconsulta(Select select, Ambito exterior, Contexto contexto, boolean unaColumna) {

        Ambito puente = new Ambito(exterior);
        Consulta consulta = compilar(select, puente, contexto);

        if (unaColumna && consulta.columnas().size() != 1) {
            throw new IllegalArgumentException("La subconsulta debe devolver una sola columna");
        }

        if (puente.correlacionado) {
            return consulta;
        }

        return repetible(consulta);
    }

    private static Consulta repetible(Consulta consulta) {
        return new Consulta(consulta.columnas(), new Repetible() {

            private List<Row> filas;

            @Override
            public void accept(Predicate<Row> destino) {

                if (filas == null) {
                    filas = consulta.filas();
                }

                for (Row fila : filas) {
                    if (!destino.test(fila)) {
                        return;
                    }
                }
            }
        }, consulta.plan());
    }

    private static boolean existe(Consulta consulta) {

        boolean[] encontrada = new boolean[1];

        consulta.recorrido().accept(fila -> {
            encontrada[0] = true;
            return false;
        });

        return encontrada[0];
    }

    private Compilada compilarLlamada(Expression.Llamada llamada, Ambito ambito, Contexto contexto) {

        if (Funciones.existe(llamada.nombre()) && !rutinas.sustituye(llamada.nombre(), contexto.paquete())) {

            if (llamada.nombre().equalsIgnoreCase("COALESCE") || llamada.nombre().equalsIgnoreCase("NULLIF")) {
                return compilarNulos(llamada, ambito, contexto);
            }

            List<Compilada> partes = new ArrayList<>();

            for (Expression argumento : llamada.argumentos()) {
                partes.add(deducir(compilar(argumento, ambito, contexto), argumento,
                        Funciones.tipoArgumento(llamada.nombre(), partes.size())));
            }

            List<Supplier<Object>> valores = partes.stream().map(Compilada::valor).toList();

            // List.of no admite el tipo desconocido de un NULL
            List<String> tipos = new ArrayList<>();
            partes.forEach(p -> tipos.add(p.tipo()));

            if (llamada.nombre().toUpperCase(Locale.ROOT).startsWith("PG_")) {
                return new Compilada(Funciones.comprobar(llamada.nombre(), tipos),
                        () -> candado(llamada.nombre().toUpperCase(Locale.ROOT), valores.get(0).get()));
            }

            if (llamada.nombre().equalsIgnoreCase("NEXTVAL")) {
                return new Compilada(Funciones.comprobar(llamada.nombre(), tipos),
                        () -> siguiente((String) valores.get(0).get(), contexto));
            }

            return new Compilada(Funciones.comprobar(llamada.nombre(), tipos),
                    () -> Funciones.llamar(llamada.nombre(), calcular(valores), zona, ahora));
        }

        Routine rutina = rutinas.buscar(llamada.nombre(), contexto.paquete());

        if (!rutina.esFuncion()) {
            throw new IllegalArgumentException(llamada.nombre() + " es un procedimiento: usa CALL");
        }

        List<Supplier<Object>> argumentos = new ArrayList<>();

        for (Expression argumento : llamada.argumentos()) {
            argumentos.add(deducir(compilar(argumento, ambito, contexto), argumento, argumentos.size() < rutina.parametros().size()
                    ? rutina.parametros().get(argumentos.size()).getTipo() : null).valor());
        }

        return new Compilada(Tipos.base(rutina.tipoRetorno()), () -> invocar(rutina, calcular(argumentos), contexto).valor());
    }

    // pg_advisory_lock y las demás: candados con número, que las aplicaciones usan para no pisarse
    private Object candado(String funcion, Object clave) {

        if (clave == null) {
            return null;
        }

        if (candados == null) {
            throw new IllegalArgumentException(funcion + " se debe llamar directamente, no dentro de una función");
        }

        long numero = ((Number) clave).longValue();

        if (funcion.equals("PG_ADVISORY_UNLOCK")) {
            return candados.soltar(numero);
        }

        boolean tomado = candados.tomar(numero, funcion.contains("XACT"), !funcion.contains("TRY"));

        return funcion.contains("TRY") ? (Object) tomado : null;
    }

    private Object siguiente(String secuencia, Contexto contexto) {

        if (secuencia == null) {
            return null;
        }

        if (contexto.soloLectura()) {
            throw new IllegalArgumentException("Una función no puede usar NEXTVAL");
        }

        Secuencias secuencias = new Secuencias(catalog, storage);

        for (User usuario : contexto.usuarios()) {
            if (!usuario.esDueno(secuencias.duenoDe(secuencia))) {
                throw new SecurityException(usuario.getNombre() + " no es dueño de la secuencia " + secuencia);
            }
        }

        return secuenciaAparte == null ? secuencias.siguiente(secuencia) : secuenciaAparte.applyAsLong(secuencia);
    }

    // Un parámetro toma el tipo de lo que tiene al lado. null si no se sabe cuál es
    private Compilada deducir(Compilada compilada, Expression expresion, String tipo) {
        return expresion instanceof Expression.Literal literal && literal.parametro() ? adaptar(compilada, literal, tipo) : compilada;
    }

    // Un texto escrito en la consulta se convierte al tipo con el que se compara: fecha > '2026-01-31'
    private Compilada adaptar(Compilada compilada, Expression expresion, String tipo) {

        if (tipo == null || tipo.equals("TEXT")
                || !(expresion instanceof Expression.Literal literal) || !(literal.valor() instanceof String)
                || Tipos.esNumerico(tipo) && !tipo.equals("DECIMAL") && !literal.parametro()) {
            return compilada;
        }

        Object valor = Tipos.convertir(literal.valor(), tipo, zona);

        return new Compilada(tipo, () -> valor);
    }

    // Lo que se guarda en una columna o variable: un texto se convierte si hace falta
    // Al cambiar el tipo de una columna se admite lo mismo que con CAST
    Object convertido(Column columna, Object valor) {
        return asignable(columna, Tipos.convertir(valor, columna.getTipo(), zona));
    }

    private Object asignable(Column columna, Object valor) {
        Object convertido = Tipos.asignar(valor, columna.getDeclaracion(), zona);
        StorageEngine.validarTipo(columna, convertido);
        return convertido;
    }

    private Compilada compilarBinaria(
            String operador, Expression a1, Compilada izquierda, Expression b1, Compilada derecha
    ) {

        // A una fecha se le suman días
        return "+-*/".contains(operador)
                ? operar(operador, a1, deducir(izquierda, a1, derecha.tipo()),
                        b1, deducir(derecha, b1, "DATE".equals(izquierda.tipo()) ? "INT" : izquierda.tipo()))
                : operar(operador, a1, izquierda, b1, derecha);
    }

    private Compilada operar(String operador, Expression a1, Compilada izquierda, Expression b1, Compilada derecha) {

        return switch (operador) {

            // Con NULL el resultado es desconocido, salvo que el otro lado ya decida
            case "AND", "OR" -> {

                Supplier<Object> a = logica(izquierda);
                Supplier<Object> b = logica(derecha);
                Boolean decisivo = operador.equals("OR");

                yield new Compilada("BOOL", () -> {

                    Object x = a.get();

                    if (decisivo.equals(x)) {
                        return x;
                    }

                    Object y = b.get();

                    return decisivo.equals(y) || x != null ? y : null;
                });
            }

            case "->", "->>" -> {

                if (izquierda.tipo() != null && !izquierda.tipo().equals("JSON")) {
                    throw new IllegalArgumentException("El operador " + operador + " necesita un valor JSON");
                }

                yield new Compilada(operador.equals("->") ? "JSON" : "TEXT", siNoHayNulos(izquierda, derecha, (a, b) -> {
                    Json encontrado = ((Json) a).buscar(b);
                    return encontrado == null || operador.equals("->") ? encontrado : encontrado.comoTexto();
                }));
            }

            // Fecha más o menos días, y días entre dos fechas
            case "+", "-" -> {

                if (!"DATE".equals(izquierda.tipo())) {
                    yield aritmetica(operador, izquierda, derecha);
                }

                if ("INT".equals(derecha.tipo())) {
                    yield new Compilada("DATE", siNoHayNulos(izquierda, derecha,
                            (a, b) -> sumarDias((LocalDate) a, operador.equals("+") ? (Integer) b : -(long) (Integer) b)));
                }

                if (operador.equals("-") && "DATE".equals(derecha.tipo())) {
                    yield new Compilada("INT", siNoHayNulos(izquierda, derecha,
                            (a, b) -> (int) (((LocalDate) a).toEpochDay() - ((LocalDate) b).toEpochDay())));
                }

                throw new IllegalArgumentException("A una fecha solo se le pueden sumar o restar días");
            }

            case "*", "/" -> aritmetica(operador, izquierda, derecha);

            case "||" -> new Compilada("TEXT", siNoHayNulos(izquierda, derecha, (a, b) -> {

                String unido = Tipos.texto(a, zona) + Tipos.texto(b, zona);

                // Duplicar un texto en un WHILE agotaría la memoria en segundos
                if (unido.length() > MAX_TEXTO) {
                    throw new IllegalArgumentException("El texto supera los " + MAX_TEXTO + " caracteres");
                }

                return unido;
            }));

            case "LIKE" -> {

                for (Compilada lado : List.of(izquierda, derecha)) {
                    if (lado.tipo() != null && !lado.tipo().equals("TEXT")) {
                        throw new IllegalArgumentException("LIKE necesita valores TEXT");
                    }
                }

                yield new Compilada("BOOL", siNoHayNulos(izquierda, derecha, (a, b) -> coincide((String) a, (String) b)));
            }

            default -> {

                Compilada x = adaptar(izquierda, a1, derecha.tipo());
                Compilada y = adaptar(derecha, b1, izquierda.tipo());

                comprobarComparables(x.tipo(), y.tipo());

                yield new Compilada("BOOL", siNoHayNulos(x, y, (a, b) -> {

                    int c = Tipos.comparar(a, b);

                    return switch (operador) {
                        case "=" -> c == 0;
                        case "!=" -> c != 0;
                        case "<" -> c < 0;
                        case "<=" -> c <= 0;
                        case ">" -> c > 0;
                        case ">=" -> c >= 0;
                        default -> throw new IllegalArgumentException("Operador no soportado: " + operador);
                    };
                }));
            }
        };
    }

    // % es cualquier texto y _ un carácter; una barra inversa delante les quita ese significado. Distingue mayúsculas y acentos.
    static boolean coincide(String texto, String patron) {

        if (patron.length() > MAX_PATRON) {
            throw new IllegalArgumentException("El patrón de LIKE supera los " + MAX_PATRON + " caracteres");
        }

        int i = 0;
        int j = 0;

        // Dónde seguir si lo que hay tras el último % no coincide: solo hace falta volver a ese
        int trasPorcentaje = -1;
        int reintento = 0;

        while (i < texto.length()) {

            if (j < patron.length() && patron.charAt(j) == '%') {
                trasPorcentaje = ++j;
                reintento = i;
                continue;
            }

            if (j < patron.length()) {

                boolean literal = patron.charAt(j) == '\\' && j + 1 < patron.length();
                int inicio = literal ? j + 1 : j;
                int esperado = patron.codePointAt(inicio);
                int actual = texto.codePointAt(i);

                if (esperado == actual || !literal && esperado == '_') {
                    i += Character.charCount(actual);
                    j = inicio + Character.charCount(esperado);
                    continue;
                }
            }

            if (trasPorcentaje == -1) {
                return false;
            }

            reintento += Character.charCount(texto.codePointAt(reintento));
            i = reintento;
            j = trasPorcentaje;
        }

        while (j < patron.length() && patron.charAt(j) == '%') {
            j++;
        }

        return j == patron.length();
    }

    private static Supplier<Object> siNoHayNulos(
            Compilada izquierda, Compilada derecha, BinaryOperator<Object> operacion
    ) {
        return () -> {
            Object a = izquierda.valor().get();
            Object b = derecha.valor().get();
            return a == null || b == null ? null : operacion.apply(a, b);
        };
    }

    private static Compilada aritmetica(String operador, Compilada izquierda, Compilada derecha) {

        for (Compilada lado : List.of(izquierda, derecha)) {
            if (lado.tipo() != null && !Tipos.esNumerico(lado.tipo())) {
                throw new IllegalArgumentException("El operador " + operador + " necesita valores numéricos");
            }
        }

        String tipo = Tipos.comun(izquierda.tipo(), derecha.tipo());

        if (!Tipos.esEntero(tipo)) {
            return new Compilada(tipo, siNoHayNulos(izquierda, derecha,
                    (a, b) -> Tipos.operar(operador, (Number) a, (Number) b)));
        }

        return new Compilada(tipo, siNoHayNulos(izquierda, derecha,
                (a, b) -> operar(operador, ((Number) a).longValue(), ((Number) b).longValue(), tipo)));
    }

    private static LocalDate sumarDias(LocalDate fecha, long dias) {

        LocalDate resultado = fecha.plusDays(dias);

        if (resultado.getYear() < 0 || resultado.getYear() > 9999) {
            throw new IllegalArgumentException("Fecha fuera de rango: " + resultado);
        }

        return resultado;
    }

    private static Object operar(String operador, long a, long b, String tipo) {

        if (operador.equals("/") && b == 0) {
            throw new IllegalArgumentException("División entre cero");
        }

        try {
            long resultado = switch (operador) {
                case "+" -> Math.addExact(a, b);
                case "-" -> Math.subtractExact(a, b);
                case "*" -> Math.multiplyExact(a, b);
                default -> Math.divideExact(a, b);
            };
            return tipo.equals("INT") ? (Object) Math.toIntExact(resultado) : (Object) resultado;
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Resultado fuera de rango para " + tipo + ": " + a + " " + operador + " " + b);
        }
    }

    private static void comprobarComparables(String a, String b) {
        if (a != null && b != null && !a.equals(b) && !(Tipos.esNumerico(a) && Tipos.esNumerico(b))) {
            throw new IllegalArgumentException("No se puede comparar " + a + " con " + b);
        }
    }

    private static void comprobarTipo(Column columna, String tipo) {
        boolean convertible = switch (columna.getTipo()) {
            case "INT", "BIGINT" -> Tipos.esEntero(tipo);
            case "FLOAT" -> Tipos.esNumerico(tipo);
            case "DECIMAL" -> Tipos.esNumerico(tipo) || "TEXT".equals(tipo);
            case "TIMESTAMP" -> "TEXT".equals(tipo) || "TIMESTAMPTZ".equals(tipo);
            default -> "TEXT".equals(tipo);
        };

        if (tipo != null && !tipo.equals(columna.getTipo()) && !convertible) {
            throw new IllegalArgumentException(
                    "La columna " + columna.getNombre() + " requiere " + columna.getTipo()
            );
        }
    }
}
