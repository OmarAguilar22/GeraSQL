package com.gerasql;

import com.gerasql.catalog.Catalog;
import com.gerasql.catalog.TableSchema;
import com.gerasql.catalog.User;
import com.gerasql.interprete.Esquemas;
import com.gerasql.interprete.Exportacion;
import com.gerasql.interprete.Interprete;
import com.gerasql.interprete.Jobs;
import com.gerasql.interprete.Restricciones;
import com.gerasql.interprete.Rutinas;
import com.gerasql.interprete.Secuencias;
import com.gerasql.lexer.app.Lexer;
import com.gerasql.lexer.dto.Token;
import com.gerasql.parser.app.AgregarColumna;
import com.gerasql.parser.app.AlterTable;
import com.gerasql.parser.app.QuitarColumna;
import com.gerasql.parser.app.AlterUser;
import com.gerasql.parser.app.Bloque;
import com.gerasql.parser.app.Call;
import com.gerasql.parser.app.CreateJob;
import com.gerasql.parser.app.CreateObject;
import com.gerasql.parser.app.CreateSchema;
import com.gerasql.parser.app.CreateTable;
import com.gerasql.parser.app.CreateUser;
import com.gerasql.parser.app.Delete;
import com.gerasql.parser.app.DropObject;
import com.gerasql.parser.app.DropUser;
import com.gerasql.parser.app.Explain;
import com.gerasql.parser.app.Export;
import com.gerasql.parser.app.Grant;
import com.gerasql.parser.app.GrantCreate;
import com.gerasql.parser.app.Insert;
import com.gerasql.parser.app.Modificacion;
import com.gerasql.parser.app.Parser;
import com.gerasql.parser.app.Secuencia;
import com.gerasql.parser.app.Select;
import com.gerasql.parser.app.SelectParaCambiar;
import com.gerasql.parser.app.Show;
import com.gerasql.parser.app.SetZona;
import com.gerasql.parser.app.Statement;
import com.gerasql.parser.app.Transaction;
import com.gerasql.parser.app.Update;
import com.gerasql.parser.dto.Expression;
import com.gerasql.parser.dto.Privilege;
import com.gerasql.parser.dto.SystemPrivilege;
import com.gerasql.storage.Blob;
import com.gerasql.storage.Credencial;
import com.gerasql.storage.Json;
import com.gerasql.storage.Page;
import com.gerasql.storage.Pager;
import com.gerasql.storage.Registro;
import com.gerasql.storage.StorageEngine;
import com.gerasql.storage.Tipos;
import com.gerasql.storage.Transaccion;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

// Una base abierta. Como Conexion, es la sesión del administrador que abrió el archivo;
// el servidor crea además una Sesion para cada cliente
public class Executor implements Conexion {

    private final Pager pager;

    // Se asignan al iniciar sesión: antes, las páginas no se pueden descifrar. Son las del motor en uso: las de la
    // transacción mientras tiene el turno, y si no las del principal
    private Pager.Escritura escritura;
    private Catalog catalog;
    private StorageEngine storage;
    private Rutinas rutinas;
    private Interprete interprete;
    private Restricciones restricciones;
    private Jobs jobs;

    private Motor motor;
    private Motor principal;

    // De transacciones que ya terminaron. Crear uno obliga a leer el catálogo y las rutinas
    private final Deque<Motor> libres = new ArrayDeque<>();

    private static final int MAX_LIBRES = 8;

    private final Transaccion.Bloqueos bloqueos = new Transaccion.Bloqueos();
    private final Map<Integer, Map<Integer, Integer>> espacioLibre = new HashMap<>();

    // Aumenta cuando pueden cambiar las funciones, procedimientos o triggers
    private long versionRutinas;

    // El último commit que cambió la estructura de una tabla
    private long ultimoDdl;

    // Con qué ranura y contraseña se descifró el archivo
    private String ranura;
    private char[] clave;

    // Para escribir. Leer no lo necesita: cada consulta ve una foto de lo confirmado.
    // Lo tiene quien ejecuta una instrucción que escribe. Entre una y otra, una transacción lo suelta y solo conserva
    // bloqueadas las filas que cambió, salvo que sea exclusiva
    // shortcut: las instrucciones que escriben van de una en una, usar varias a la vez cuando un procesador no baste
    private final Semaphore turno = new Semaphore(1, true);

    private static final int ESPERA_TURNO = 10;

    // La transacción que conserva el turno hasta terminar, o null
    private volatile Transaccion exclusiva;

    private static final String OCUPADA = "La base está ocupada con la transacción de otro usuario: inténtalo de nuevo";

    // La que tiene el turno
    private Sesion sesion;

    // null en el servidor
    private Sesion local;

    // Contra la que se comprueban los usuarios que no existen, para tardar lo mismo
    private static final Credencial IMPOSIBLE = Credencial.imposible();

    // Lo que una instrucción puede acumular antes de responder, en caracteres
    private static final int MAX_RESULTADO = 64 << 20;

    // Tiempo máximo de cada instrucción; cero si no hay
    private Duration limite = Duration.ZERO;

    private Path copiaAnterior;

    private final Registro registro;

    // Hay una nueva sin confirmar
    private boolean llaveNueva;

    private boolean cerrado;

    // Sigue a otro servidor: solo cambia con lo que este le envía
    private volatile boolean replica;

    public Executor(Path archivo) {
        this(archivo, null);
    }

    // testigo: archivo que delata si se restauró una copia antigua, o null
    public Executor(Path archivo, Path testigo) {
        pager = new Pager(archivo, testigo);
        registro = new Registro(archivo);
    }

    private static final class Candado {

        private final Transaccion titular;
        private int veces;
        private boolean deLaTransaccion;

        private Candado(Transaccion titular) {
            this.titular = titular;
        }
    }

    private static final Set<String> QUE_ESCRIBEN = Set.of("NEXTVAL", "UPDATE", "PG_ADVISORY_LOCK", "PG_ADVISORY_XACT_LOCK",
            "PG_TRY_ADVISORY_LOCK", "PG_TRY_ADVISORY_XACT_LOCK", "PG_ADVISORY_UNLOCK");

    public final class Sesion implements Conexion {

        private final String usuario;
        private Credencial credencial;
        private boolean enTransaccion;

        // Los que tomó con pg_advisory_lock. Solo se tocan con el turno
        private final Map<Long, Candado> candados = new HashMap<>();

        private final Interprete.Candados pedirCandados = new Interprete.Candados() {

            // shortcut: si la instrucción se repite por esperar otra fila, cuenta dos veces: pedirlo en un SELECT aparte
            @Override
            public boolean tomar(long clave, boolean deLaTransaccion, boolean esperar) {
                return tomarCandado(clave, deLaTransaccion, esperar);
            }

            @Override
            public boolean soltar(long clave) {
                return soltarCandado(clave);
            }
        };

        // null hasta que la transacción escribe por primera vez
        private Motor propio;
        private Transaccion transaccion;
        private ZoneId zona = ZoneId.systemDefault();
        private boolean json;

        private Sesion(String usuario, Credencial credencial) {
            this.usuario = usuario;
            this.credencial = credencial;
        }

        private boolean tomarCandado(long clave, boolean deLaTransaccion, boolean esperar) {

            Candado candado = candados.get(clave);

            if (candado == null) {

                candado = new Candado(new Transaccion(bloqueos, false));

                try {
                    candado.titular.tomarCandado(clave);
                } catch (Transaccion.Ocupado e) {
                    if (esperar) {
                        throw e;
                    }
                    return false;
                }

                candados.put(clave, candado);
            }

            candado.veces += deLaTransaccion ? 0 : 1;
            candado.deLaTransaccion |= deLaTransaccion;

            return true;
        }

        private boolean soltarCandado(long clave) {

            Candado candado = candados.get(clave);

            if (candado == null || candado.veces == 0) {
                return false;
            }

            candado.veces--;
            quitarCandados(false, false);

            return true;
        }

        // finTransaccion: suelta los de la transacción. todos: al cerrar la sesión
        private void soltarCandados(boolean finTransaccion, boolean todos) {

            if (candados.isEmpty()) {
                return;
            }

            turno.acquireUninterruptibly();

            try {
                quitarCandados(finTransaccion, todos);
            } finally {
                turno.release();
            }
        }

        private void quitarCandados(boolean finTransaccion, boolean todos) {
            candados.values().removeIf(candado -> {
                candado.deLaTransaccion &= !finTransaccion;
                boolean libre = todos || candado.veces == 0 && !candado.deLaTransaccion;
                if (libre) {
                    bloqueos.terminar(candado.titular);
                }
                return libre;
            });
        }

        // Un SELECT entrega QueryResult.encabezadoJson y filaJson; lo demás, líneas con un texto en JSON
        void setJson(boolean json) {
            this.json = json;
        }

        @Override
        public boolean isEnTransaccion() {
            return enTransaccion;
        }

        @Override
        public void execute(String sql, Consumer<String> salida) {
            execute(sql, null, List.of(), salida);
        }

        // tokens: los de una de las instrucciones de sql, o null si es una sola. parametros: los valores de $1, $2...
        void execute(String sql, List<Token> tokens, List<Expression.Literal> parametros, Consumer<String> salida) {

            Instant momento = Instant.now();
            long inicio = System.nanoTime();
            String error = null;

            try {
                procesar(sql, tokens, parametros, salida);
            } catch (RuntimeException | Error e) {
                error = String.valueOf(e.getMessage());
                throw e;
            } finally {
                if (!enTransaccion) {
                    soltarCandados(true, false);
                }
                registro.anotar(momento, usuario, System.nanoTime() - inicio, error, sql);
            }
        }

        private void procesar(
                String sql, List<Token> yaLeidos, List<Expression.Literal> parametros, Consumer<String> destino
        ) {

            List<Token> tokens = yaLeidos == null ? Lexer.analizar(sql) : yaLeidos;
            Statement stmt = new Parser(tokens, parametros).parse();
            Consumer<String> salida = json && !devuelveFilas(stmt)
                    ? parte -> destino.accept(Json.cadena(parte) + "\n") : destino;

            if (stmt instanceof SetZona cambio) {
                zona = Tipos.zona(cambio.zona());
                salida.accept("Zona horaria: " + zona);
                return;
            }

            // COMMIT y ROLLBACK sí: terminan ya
            if (transaccion != null && transaccion.isVencida() && !(stmt instanceof Transaction)) {
                abandonar();
                throw new IllegalStateException("La transacción duraba demasiado y otros la esperaban: se revirtió");
            }

            // Fuera del turno: tarda a propósito
            if (stmt instanceof AlterUser alter) {
                comprobarActual(alter);
            }

            // Un SELECT con NEXTVAL, un candado o un FOR UPDATE dentro también escribe
            boolean consulta = (stmt instanceof Select || stmt instanceof Explain || stmt instanceof Export
                    || stmt instanceof Show)
                    && tokens.stream().noneMatch(t -> !t.getTipo().equals("STRING") && QUE_ESCRIBEN.contains(t.getValor().toUpperCase(Locale.ROOT)));

            if (replica && !consulta && !(stmt instanceof Transaction)) {
                throw new IllegalStateException("Este servidor es una copia de otro y solo admite consultas");
            }

            // Hasta que cambie algo, una transacción lee como los demás: lo último confirmado
            if (propio == null && consulta) {
                leer(stmt, salida);
                return;
            }

            // Lo que no es una consulta solo se da por hecho cuando está en el disco
            StringBuilder resultado = new StringBuilder();
            long commit = stmt instanceof Transaction t ? transaccion(t.tipo(), resultado)
                    : escribir(stmt, sql, consulta ? salida : parte -> acumular(resultado, parte), () -> resultado.setLength(0));

            if (!enTransaccion) {
                pager.confirmar(commit);
            }

            if (!consulta) {
                salida.accept(resultado.toString());
            }
        }

        // Quien encuentre una sesión abierta no debe poder quedarse con la cuenta
        private void comprobarActual(AlterUser alter) {

            boolean propia = normalizar(alter.nombre()).equals(usuario);

            if (propia != (alter.actual() != null)) {
                throw new IllegalArgumentException(propia
                        ? "Para cambiar tu contraseña, añade al final REPLACE 'la actual'"
                        : "REPLACE solo sirve para cambiar tu propia contraseña");
            }

            if (propia && !credencial.acepta(usuario, alter.actual().toCharArray())) {
                throw new SecurityException("La contraseña actual no es correcta");
            }
        }

        void exigirAdmin() {
            try (Pager.Instantanea foto = pager.instantanea()) {

                Catalog leido = lectura(foto).catalog();
                comprobarVigente(leido);

                if (!leido.buscarUsuario(usuario).isAdmin()) {
                    throw new SecurityException("Solo un administrador puede copiar la base");
                }
            }
        }

        private boolean isExclusiva() {
            return transaccion != null && transaccion.isExclusiva();
        }

        // Si otra transacción tiene bloqueado algo que necesita, deshace la instrucción, espera y vuelve a empezar.
        // Devuelve el commit que hay que confirmar
        private long escribir(Statement stmt, String sql, Consumer<String> salida, Runnable repetir) {

            Adelantado adelantado = isExclusiva() ? null : adelantar(stmt);
            long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(ESPERA_TURNO);
            Transaccion suelta = new Transaccion(bloqueos, true);
            boolean solo = !soloCambiaFilas(stmt);
            boolean puerta = false;

            try {

                while (true) {

                    Transaccion actual = null;
                    Set<Transaccion> titulares;

                    if (!isExclusiva()) {
                        tomarTurno();
                    }

                    sesion = this;

                    try {

                        actual = preparar(suelta);
                        comprobarVigente(catalog);

                        // Antes de detener a los demás: quien no tiene permiso no debe poder hacerlo
                        if (solo) {
                            autorizar(stmt);
                        }

                        if (!actual.isExclusiva() && (solo || actual.isNecesitaExclusiva())) {
                            puerta = true;
                            bloqueos.exigirSolo(actual);
                            actual.hacerExclusiva();
                            exclusiva = enTransaccion ? actual : null;
                        }

                        // Si cambió alguna tabla, lo encontrado puede no servir
                        if (adelantado != null && ultimoDdl <= adelantado.commit()) {
                            interprete.setAdelanto(adelantado.adelanto(),
                                    pageId -> escritura.cambioDesde(pageId, adelantado.commit()));
                        }

                        interprete.setCandados(pedirCandados);
                        ejecutarInstruccion(stmt, sql, salida);

                        if (solo && !enTransaccion) {
                            cambiaronRutinas();
                        }

                        // Cambiar la propia contraseña no cierra la sesión
                        if (stmt instanceof AlterUser alter && normalizar(alter.nombre()).equals(usuario)) {
                            credencial = catalog.buscarUsuario(usuario).getCredencial();
                        }

                        return pager.ultimoCommit();

                    } catch (Transaccion.Ocupado e) {

                        titulares = e.getTitulares();

                        if (actual != null && bloqueos.seBloquean(actual, titulares)) {
                            terminar(false);
                            throw new IllegalStateException("Dos transacciones se esperaban una a la otra."
                                    + " La transacción se revirtió: vuelve a intentarla");
                        }

                        if (actual != null) {
                            bloqueos.anotarEspera(actual, titulares);
                        }

                    } finally {

                        interprete.setAdelanto(null, null);
                        interprete.setCandados(null);
                        confirmarSecuencias();

                        // Si no hizo nada, como cuando le falta permiso, no debe detener a quien cambie tablas
                        if (propio != null && transaccion.isVacia() && !propio.escritura.tieneCambios()) {
                            terminar(false);
                            enTransaccion = true;
                        }

                        usar(principal);

                        if (!isExclusiva()) {
                            turno.release();
                        }
                    }

                    repetir.run();
                    titulares.forEach(Transaccion::esperada);

                    try {
                        if (!bloqueos.esperar(titulares, limite)) {
                            throw new IllegalStateException(OCUPADA);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Operación interrumpida", e);
                    } finally {
                        if (actual != null) {
                            bloqueos.anotarEspera(actual, Set.of());
                        }
                    }
                }

            } finally {
                if (puerta) {
                    bloqueos.quitarPuerta();
                }
            }
        }

        private record Adelantado(Interprete.Adelanto adelanto, long commit) {
        }

        // null si no compensa, o si falla: el error saldrá al ejecutar la instrucción
        private Adelantado adelantar(Statement stmt) {

            if (!(stmt instanceof Update || stmt instanceof Delete)) {
                return null;
            }

            try (Pager.Instantanea foto = pager.instantanea()) {

                Catalog leido = lectura(foto).catalog();
                Interprete.Adelanto adelanto = lector(foto).adelantar(stmt, leido.buscarUsuario(usuario), zona);

                return adelanto == null ? null : new Adelantado(adelanto, foto.commit());

            } catch (RuntimeException e) {
                return null;
            } catch (StackOverflowError e) {
                pager.vaciarCache();
                return null;
            }
        }

        private Interprete lector(Pager.Instantanea foto) {

            Lectura lectura = lectura(foto);
            Interprete lector = new Interprete(
                    lectura.catalog(), new StorageEngine(lectura.catalog(), foto, registro), lectura.rutinas()
            );

            lector.setLimite(limite);

            return lector;
        }

        // Pone en uso el motor que corresponde, al día con lo último confirmado
        private Transaccion preparar(Transaccion suelta) {

            if (!enTransaccion) {
                usar(principal);
                ponerAlDia();
                storage.setTransaccion(suelta);
                return suelta;
            }

            if (propio == null) {

                Transaccion nueva = new Transaccion(bloqueos, false);
                bloqueos.abrir(nueva);
                transaccion = nueva;
                propio = libres.isEmpty() ? new Motor(pager.nuevaEscritura()) : libres.pop();
                propio.storage.setTransaccion(nueva);
            }

            usar(propio);

            if (!escritura.isObsoleta()) {
                ponerAlDia();
                return transaccion;
            }

            try {

                escritura.vaciar();
                storage.revertida();
                catalog.cargar();
                propio.version = pager.versionCatalogo();
                storage.reaplicar();
                catalog.escribirCambios();

                return transaccion;

            } catch (RuntimeException e) {
                terminar(false);
                throw new IllegalStateException(e.getMessage() + ". La transacción se revirtió", e);
            }
        }

        // Al acabar la transacción. Hay que tener el turno, y lo conserva
        private void terminar(boolean confirmar) {

            enTransaccion = false;

            if (propio == null) {
                return;
            }

            boolean reutilizable = false;

            try {

                usar(propio);

                if (confirmar) {
                    escribirTodo();
                    if (isExclusiva()) {
                        cambiaronRutinas();
                    }
                } else {
                    revertir();
                }

                reutilizable = !pager.isFallido();

            } finally {

                if (reutilizable && libres.size() < MAX_LIBRES) {
                    libres.push(propio);
                } else {
                    propio.escritura.close();
                }

                if (isExclusiva()) {
                    exclusiva = null;
                }

                bloqueos.terminar(transaccion);
                propio = null;
                transaccion = null;
                usar(principal);
            }
        }

        private long transaccion(Transaction.Tipo tipo, StringBuilder resultado) {

            if (enTransaccion == (tipo == Transaction.Tipo.BEGIN)) {
                throw new IllegalArgumentException(
                        enTransaccion ? "Ya hay una transacción abierta" : "No hay ninguna transacción abierta"
                );
            }

            if (tipo == Transaction.Tipo.BEGIN) {
                enTransaccion = true;
                resultado.append("Transacción iniciada");
                return 0;
            }

            boolean confirmar = tipo == Transaction.Tipo.COMMIT;
            boolean exclusiva = isExclusiva();

            resultado.append(confirmar ? "Transacción confirmada" : "Transacción revertida");

            if (propio == null) {
                enTransaccion = false;
                return 0;
            }

            if (!exclusiva) {
                turno.acquireUninterruptibly();
            }

            sesion = this;

            try {

                if (confirmar) {
                    preparar(null);
                    comprobarVigente(catalog);
                }

                terminar(confirmar);

                return pager.ultimoCommit();

            } catch (RuntimeException | StackOverflowError e) {
                if (enTransaccion) {
                    terminar(false);
                }
                throw new IllegalStateException(e.getMessage() + ". La transacción se revirtió", e);
            } finally {
                usar(principal);
                turno.release();
            }
        }

        private void leer(Statement stmt, Consumer<String> salida) {
            try (Pager.Instantanea foto = pager.instantanea()) {

                Lectura lectura = lectura(foto);

                comprobarVigente(lectura.catalog());

                if (stmt instanceof Export) {
                    Exportacion.escribir(lectura.catalog(), new StorageEngine(lectura.catalog(), foto, registro), lectura.rutinas(),
                            lectura.catalog().buscarUsuario(usuario), salida);
                    return;
                }

                lector(foto).ejecutar(stmt, lectura.catalog().buscarUsuario(usuario), zona, json, salida);

            } catch (StackOverflowError e) {
                pager.vaciarCache();
                throw new IllegalStateException("La instrucción es demasiado compleja", e);
            }
        }

        // Eliminar un usuario o cambiar su contraseña cierra sus otras sesiones
        private void comprobarVigente(Catalog catalog) {
            if (!catalog.existeUsuario(usuario) || !Arrays.equals(
                    catalog.buscarUsuario(usuario).getCredencial().bytes(), credencial.bytes())) {
                throw new SecurityException("La sesión ya no es válida: vuelve a entrar");
            }
        }

        // Una transacción sin confirmar se pierde
        @Override
        public void close() {
            try {
                abandonar();
            } finally {
                soltarCandados(true, true);
            }
        }

        private void abandonar() {

            if (!enTransaccion) {
                return;
            }

            if (!isExclusiva() && propio != null) {
                turno.acquireUninterruptibly();
            }

            boolean conTurno = propio != null;

            try {
                sesion = this;
                terminar(false);
            } finally {
                if (conTurno) {
                    turno.release();
                }
            }
        }
    }

    // Todo lo que hace falta para trabajar sobre los cambios de una transacción
    private final class Motor {

        private final Pager.Escritura escritura;
        private final Catalog catalog;
        private final StorageEngine storage;
        private final Rutinas rutinas;
        private final Interprete interprete;
        private final Restricciones restricciones;
        private final Jobs jobs;

        // Las del catálogo y las rutinas que tiene en memoria
        private long version = pager.versionCatalogo();
        private long rutinasLeidas = versionRutinas;

        private Motor(Pager.Escritura escritura) {
            this(escritura, new Catalog(escritura));
            interprete.setSecuenciaAparte(this::siguiente);
        }

        private Motor(Pager.Escritura escritura, Catalog catalog) {
            this.escritura = escritura;
            this.catalog = catalog;
            storage = new StorageEngine(catalog, escritura, registro, espacioLibre);
            rutinas = new Rutinas(catalog, storage);
            interprete = new Interprete(catalog, storage, rutinas);
            interprete.setLimite(limite);
            restricciones = new Restricciones(catalog, storage, rutinas, interprete);
            jobs = new Jobs(catalog, storage);
        }

        // Se guarda al terminar la instrucción, aunque la transacción se deshaga después
        private long siguiente(String secuencia) {

            if (sesion.isExclusiva()) {
                return new Secuencias(catalog, storage).siguiente(secuencia);
            }

            if (principal.version != pager.versionCatalogo()) {
                principal.recargar();
            }

            return new Secuencias(principal.catalog, principal.storage).siguiente(secuencia);
        }

        // Lo que hay en memoria debe coincidir con las páginas
        private void recargar() {
            catalog.cargar();
            rutinas.cargar();
            version = pager.versionCatalogo();
            rutinasLeidas = versionRutinas;
        }
    }

    private void usar(Motor nuevo) {
        motor = nuevo;
        escritura = nuevo.escritura;
        catalog = nuevo.catalog;
        storage = nuevo.storage;
        rutinas = nuevo.rutinas;
        interprete = nuevo.interprete;
        restricciones = nuevo.restricciones;
        jobs = nuevo.jobs;
    }

    // Otra transacción pudo cambiar el catálogo
    private void ponerAlDia() {
        if (motor.rutinasLeidas != versionRutinas) {
            motor.recargar();
        } else if (motor.version != pager.versionCatalogo()) {
            catalog.cargar();
            motor.version = pager.versionCatalogo();
        }
    }

    // Los demás motores las leerán otra vez
    private void cambiaronRutinas() {
        versionRutinas++;
        ultimoDdl = pager.ultimoCommit();
        motor.rutinasLeidas = versionRutinas;
    }

    // Los números que tomó una transacción
    private void confirmarSecuencias() {
        if (principal.escritura.tieneCambios() && !pager.isFallido()) {
            usar(principal);
            escribirTodo();
        }
    }

    // Catálogo y rutinas de una versión. Los comparten todas las consultas mientras no cambien
    private record Lectura(long version, Catalog catalog, Rutinas rutinas) {
    }

    private volatile Lectura lectura;

    private Lectura lectura(Pager.Instantanea foto) {

        Lectura actual = lectura;

        if (actual == null || actual.version() != foto.versionCatalogo()) {
            Catalog leido = new Catalog(foto);
            actual = new Lectura(foto.versionCatalogo(), leido, new Rutinas(leido, new StorageEngine(leido, foto, registro)));
            lectura = actual;
        }

        return actual;
    }

    // Termina la transacción, pero no espera al disco
    private void escribirTodo() {

        catalog.escribirCambios();

        if (motor == null) {
            pager.commit();
        } else {
            pager.commit(escritura);
            storage.confirmada();
            motor.version = pager.versionCatalogo();
        }

        if (llaveNueva) {
            usarLlaves();
        }
    }

    // Prepara el registro de consultas, y sus tablas si aún no existen
    private void abrirRegistro() {

        if (!catalog.existeTabla(Registro.TABLA)) {
            catalog.crearTabla(new TableSchema(Registro.TABLA, Registro.COLUMNAS, null));
            catalog.crearTabla(new TableSchema(Registro.LLAVES, Registro.COLUMNAS_LLAVES, null));
            cambiarLlaveDelRegistro();
            confirmarTodo();
        } else {
            usarLlaves();
        }
    }

    // Las anteriores se conservan: con ellas se lee lo que ya estaba anotado
    private void cambiarLlaveDelRegistro() {
        TableSchema tabla = catalog.buscarTabla(Registro.LLAVES);
        storage.insertar(tabla, List.of(storage.recorrer(tabla).size() + 1, new Blob(Registro.nuevaLlave())));
        llaveNueva = true;
    }

    private void usarLlaves() {

        Map<Integer, byte[]> llaves = new HashMap<>();

        for (StorageEngine.Ubicacion ubicacion : storage.recorrer(catalog.buscarTabla(Registro.LLAVES))) {
            List<Object> fila = ubicacion.fila().getValores();
            llaves.put((Integer) fila.get(0), ((Blob) fila.get(1)).getBytes());
        }

        llaveNueva = false;
        registro.abrir(llaves);
    }

    // Falla si tiene algo que se perdería
    void vaciarParaReplica() {

        if (catalog.getSchemas().values().stream().anyMatch(tabla -> !tabla.getTableName().startsWith("SYS_"))) {
            throw new IllegalStateException("Esta base ya tiene tablas y se perderían: para copiar otra, prepara una nueva");
        }

        registro.vaciar();
    }

    void setReplica() {
        replica = true;
    }

    Pager getPager() {
        return pager;
    }

    byte[] huellas() {
        try (Pager.Instantanea foto = pager.instantanea()) {
            return foto.huellas();
        }
    }

    // Lo que envía Replica.enviar: una transacción entera, o nada si solo avisa de que sigue ahí
    void copiar(DataInputStream entrada) throws IOException {

        int paginas = entrada.readInt();
        boolean cambioCatalogo = entrada.readBoolean();

        if (paginas == 0) {
            return;
        }

        tomarTurno();

        try {

            for (int i = 0; i < paginas; i++) {

                int pageId = entrada.readInt();
                byte[] bytes = new byte[Page.SIZE];
                entrada.readFully(bytes);

                pager.getPrincipal().reemplazar(pageId, bytes);
                pager.aliviar();
            }

            if (cambioCatalogo) {
                pager.catalogoCambiado();
            }

            pager.confirmar(pager.commit());

            if (cambioCatalogo) {
                catalog.cargar();
                motor.version = pager.versionCatalogo();
                usarLlaves();
            }

        } catch (IOException | RuntimeException e) {
            pager.rollback();
            throw e;
        } finally {
            turno.release();
        }
    }

    private void confirmarTodo() {
        escribirTodo();
        pager.confirmar(pager.ultimoCommit());
    }

    private void tomarTurno() {

        Transaccion titular = exclusiva;

        if (titular != null) {
            titular.esperada();
        }

        try {
            if (!turno.tryAcquire(ESPERA_TURNO, TimeUnit.SECONDS)) {
                throw new IllegalStateException(OCUPADA);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Operación interrumpida", e);
        }
    }

    // true si hay que llamar a crearAdministrador en vez de iniciarSesion
    public boolean sinUsuarios() {
        return pager.sinUsuarios();
    }

    // Devuelve la ruta del respaldo sin cifrar, o null si la base es nueva
    public Path crearAdministrador(String nombre, char[] password) {

        if (!nombre.matches("[\\p{L}_][\\p{L}\\p{Nd}_]*")) {
            throw new IllegalArgumentException("El nombre solo puede tener letras, números y '_'");
        }

        Path respaldo;

        try {
            respaldo = pager.inicializar(normalizar(nombre), password);
            catalog = new Catalog(pager);
            catalog.crearUsuario(normalizar(nombre), true, Credencial.crear(normalizar(nombre), password));
            confirmarTodo();
        } catch (RuntimeException e) {
            pager.rollback();
            throw e;
        }

        abrirMotor(normalizar(nombre), password);
        abrirRegistro();
        local = new Sesion(ranura, catalog.buscarUsuario(ranura).getCredencial());

        return respaldo;
    }

    // Abre el archivo directamente: solo pueden los administradores
    public boolean iniciarSesion(String nombre, char[] password) {

        if (!pager.desbloquear(normalizar(nombre), password)) {
            return false;
        }

        catalog = new Catalog(pager);

        // En los formatos anteriores, cualquier usuario podía descifrar el archivo
        if (!catalog.existeUsuario(normalizar(nombre)) || !catalog.buscarUsuario(normalizar(nombre)).isAdmin()) {
            throw new SecurityException("Solo un administrador puede abrir el archivo directamente: usa el servidor");
        }

        abrirMotor(normalizar(nombre), password);
        actualizarCatalogo();
        abrirRegistro();
        local = new Sesion(ranura, catalog.buscarUsuario(ranura).getCredencial());

        return true;
    }

    // Para el servidor: los usuarios entran después con abrirSesion
    public void abrirConLlave(char[] llave) {

        if (!pager.desbloquear(Pager.SERVIDOR, llave)) {
            throw new IllegalStateException("La llave no abre esta base de datos: vuelve a ejecutar --preparar");
        }

        catalog = new Catalog(pager);
        abrirMotor(Pager.SERVIDOR, llave);
        actualizarCatalogo();
        abrirRegistro();
    }

    private void actualizarCatalogo() {

        if (!catalog.isVersionAnterior()) {
            return;
        }

        copiaAnterior = pager.actualizarFormato();
        catalog.importarCredenciales(pager::ranura);
        catalog.getUsuarios().stream().filter(u -> !u.isAdmin()).forEach(u -> pager.quitarRanura(u.getNombre()));
        restricciones.reconstruirIndices();
        catalog.guardar();
        confirmarTodo();
    }

    // Copia que se hizo al convertir un formato anterior, o null
    public Path getCopiaAnterior() {
        return copiaAnterior;
    }

    private void abrirMotor(String nombre, char[] password) {
        ranura = nombre;
        clave = password;
        principal = new Motor(pager.getPrincipal(), catalog);
        usar(principal);
    }

    // Comprueba la contraseña con la base ya abierta. Devuelve null si no es correcta
    public Sesion abrirSesion(String nombre, char[] password) {

        String usuario = normalizar(nombre);

        Credencial credencial;
        boolean sinRanura;

        try (Pager.Instantanea foto = pager.instantanea()) {
            Catalog leido = lectura(foto).catalog();
            credencial = leido.existeUsuario(usuario) ? leido.buscarUsuario(usuario).getCredencial() : IMPOSIBLE;
            sinRanura = !replica && ranura.equals(Pager.SERVIDOR) && leido.existeUsuario(usuario)
                    && leido.buscarUsuario(usuario).isAdmin() && pager.ranura(usuario) == null;
        }

        // Tarda a propósito
        if (!credencial.acepta(usuario, password)) {
            return null;
        }

        Sesion nueva = new Sesion(usuario, credencial);

        if (!sinRanura) {
            return nueva;
        }

        // Al cambiar la clave maestra se perdió su ranura, y solo ahora se conoce su contraseña
        tomarTurno();

        try {
            ponerAlDia();
            nueva.comprobarVigente(catalog);
            pager.ponerRanura(usuario, password);
            confirmarTodo();
        } finally {
            turno.release();
        }

        return nueva;
    }

    // Cambia la clave maestra y guarda en destino una llave con la que el servidor podrá abrir la base
    public void crearLlaveServidor(Path destino) throws IOException {

        byte[] azar = new byte[32];
        new SecureRandom().nextBytes(azar);
        String llave = Base64.getEncoder().encodeToString(azar);

        pager.cambiarLlave(ranura, clave);
        pager.ponerRanura(Pager.SERVIDOR, llave.toCharArray());
        Pager.guardarSecreto(destino, llave);
        cambiarLlaveDelRegistro();
        confirmarTodo();
    }

    // password es null si se elimina el administrador
    private void cambiarRanura(String nombre, char[] password) {

        if (ranura.equals(Pager.SERVIDOR)) {

            // Quien tuviera la clave maestra ya no podrá leer nada nuevo
            pager.cambiarLlave(ranura, clave);
            cambiarLlaveDelRegistro();

        } else if (pager.ranura(Pager.SERVIDOR) != null) {
            throw new IllegalArgumentException("Esta base tiene servidor: cambia sus administradores conectado a él");
        } else if (password == null) {
            pager.quitarRanura(nombre);
        }

        if (password != null) {
            pager.ponerRanura(nombre, password);
        }

        if (nombre.equals(ranura)) {
            clave = password;
        }
    }

    public void setLimite(Duration limite) {
        this.limite = limite;
        interprete.setLimite(limite);
        libres.forEach(libre -> libre.interprete.setLimite(limite));
    }

    // Para las pruebas
    void setMaximoTransaccion(Duration maximo) {
        bloqueos.setMaximo(maximo);
    }

    public boolean isFallido() {
        return pager.isFallido();
    }

    @Override
    public boolean isEnTransaccion() {
        return local != null && local.enTransaccion;
    }

    @Override
    public void execute(String sql, Consumer<String> salida) {

        if (local == null) {
            throw new IllegalStateException("Hay que iniciar sesión");
        }

        local.execute(sql, salida);
    }

    private void ejecutarInstruccion(Statement stmt, String sql, Consumer<String> salida) {

        if (sesion.enTransaccion) {
            escritura.marcar();
            storage.marcar();
            sesion.transaccion.marcar();
        }

        try {

            autorizar(stmt);

            ejecutar(stmt, sql, salida);

            // Deshacer una instrucción posterior vuelve a leer el catálogo de sus páginas
            catalog.escribirCambios();

            if (!sesion.enTransaccion) {
                escribirTodo();
            }

        } catch (IllegalArgumentException | SecurityException | Transaccion.Ocupado e) {

            // Error de la instrucción: se deshace solo ella y la transacción puede continuar
            if (sesion.enTransaccion) {
                escritura.volverAMarca();
                storage.volverAMarca();
                sesion.transaccion.volverAMarca();
                motor.recargar();
            } else {
                revertir();
            }

            throw e;

        } catch (RuntimeException | Error e) {

            // También si se agota la memoria: la siguiente instrucción guardaría lo que quedó a medias
            boolean habiaTransaccion = sesion.enTransaccion;

            if (e instanceof Error) {
                pager.vaciarCache();
            }

            if (habiaTransaccion) {
                sesion.terminar(false);
            } else {
                revertir();
            }

            throw new IllegalStateException(
                    (e instanceof StackOverflowError ? "La instrucción es demasiado compleja"
                            : e instanceof OutOfMemoryError ? "La instrucción necesita demasiada memoria" : e.getMessage())
                            + (habiaTransaccion ? ". La transacción se revirtió" : ""), e);

        } finally {
            escritura.quitarMarca();
        }
    }

    // Ejecuta los jobs que ya tocan, cada uno con los permisos de su dueño y en su propia transacción.
    // Los que necesitan algo que otra transacción tiene bloqueado quedan para después. Devuelve cuántos ejecutó
    public int ejecutarJobs(Instant ahora) {

        if (jobs == null || replica || !turno.tryAcquire()) {
            return 0;
        }

        try {
            usar(principal);
            ponerAlDia();
            storage.setTransaccion(new Transaccion(bloqueos, true));
            return ejecutarPendientes(ahora);
        } catch (RuntimeException | Error e) {

            // Lo que quedara a medias lo guardaría la siguiente instrucción
            if (e instanceof Error) {
                pager.vaciarCache();
            }

            revertir();
            throw e;

        } finally {
            turno.release();
        }
    }

    private int ejecutarPendientes(Instant ahora) {

        int ejecutados = 0;

        for (Jobs.Job job : jobs.pendientes(ahora)) {

            Instant momento = Instant.now();
            long inicio = System.nanoTime();
            String error = null;

            try {

                StringBuilder resultado = new StringBuilder();

                interprete.ejecutar(job.definicion().accion(), catalog.buscarUsuario(job.dueno()),
                        ZoneId.systemDefault(), false, parte -> acumular(resultado, parte));

                jobs.registrar(job.definicion(), resultado.toString(), ahora);
                confirmarTodo();

            } catch (Transaccion.Ocupado e) {
                // Sigue pendiente: se intenta otra vez cuando termine la transacción que tiene bloqueadas sus filas
                revertir();
                continue;

            } catch (RuntimeException | Error e) {

                if (e instanceof Error) {
                    pager.vaciarCache();
                }

                error = String.valueOf(e.getMessage());
                revertir();
                jobs.registrar(job.definicion(), "Error: " + e.getMessage(), ahora);
                confirmarTodo();
            }

            registro.anotar(momento, job.dueno(), System.nanoTime() - inicio, error, "JOB " + job.definicion().nombre());
            ejecutados++;
        }

        return ejecutados;
    }

    private static void acumular(StringBuilder resultado, String parte) {

        if (resultado.length() + parte.length() > MAX_RESULTADO) {
            throw new IllegalArgumentException("El resultado es demasiado grande: divídelo en varias instrucciones");
        }

        resultado.append(parte);
    }

    private static boolean soloCambiaFilas(Statement stmt) {
        return stmt instanceof Select || stmt instanceof SelectParaCambiar || stmt instanceof Explain || stmt instanceof Show
                || stmt instanceof Export || stmt instanceof Modificacion || stmt instanceof Call || stmt instanceof Bloque;
    }

    private void revertir() {

        llaveNueva = false;
        escritura.vaciar();
        pager.deshacerCifrado();
        storage.revertida();

        if (!pager.isFallido()) {
            motor.recargar();
        }
    }

    private void autorizar(Statement stmt) {

        User actual = catalog.buscarUsuario(sesion.usuario);

        switch (stmt) {

            // Interprete comprueba los permisos de cada tabla
            case Select select -> {
            }

            case SelectParaCambiar select -> {
            }

            case Explain explain -> {
            }

            case Show show -> {
            }

            case Export export -> {
            }

            case Insert insert -> {
            }

            case Update update -> {
            }

            case Delete delete -> {
            }

            case Call call -> {
            }

            // Los permisos se comprueban en cada tabla que toca
            case Bloque bloque -> {
            }

            // Cada usuario puede cambiar su propia contraseña
            case AlterUser alter when normalizar(alter.nombre()).equals(sesion.usuario) -> {
            }

            case CreateTable create -> {

                String esquema = Esquemas.de(create.tableName());

                // En un esquema solo crea tablas su dueño, que no necesita otro permiso
                if (esquema == null) {
                    exigirCreacion(actual, SystemPrivilege.TABLE);
                } else {
                    exigirDueno(actual, esquemas().duenoDe(esquema), esquema);
                }
            }

            case AlterTable alter -> exigirTabla(actual, alter.tableName());

            case AgregarColumna nueva -> exigirTabla(actual, nueva.tableName());

            case QuitarColumna quitar -> exigirTabla(actual, quitar.tableName());

            case Secuencia secuencia -> {
                if (secuencia.crear()) {
                    exigirCreacion(actual, SystemPrivilege.TABLE);
                } else {
                    exigirDueno(actual, secuencias().duenoDe(secuencia.nombre()), secuencia.nombre());
                }
            }

            case CreateJob create -> exigirCreacion(actual, SystemPrivilege.JOB);

            case CreateObject create -> {

                if (create instanceof CreateObject.CreateTrigger trigger) {
                    exigirCreacion(actual, SystemPrivilege.TRIGGER);
                    exigirTabla(actual, trigger.tableName());
                } else {
                    exigirCreacion(actual, SystemPrivilege.PROCEDURE);
                }

                if (create.reemplazar() && rutinas.existe(create.nombre())) {
                    exigirDueno(actual, catalog.duenoDe(create.nombre()), create.nombre());
                }
            }

            case DropObject drop -> {
                if (drop.siExiste() && !existe(drop)) {
                    break;
                }

                switch (drop.tipo()) {
                    case "TABLE" -> {
                        exigirTabla(actual, drop.nombre());
                        // CASCADE también cambia las tablas que apuntan a esta
                        if (drop.cascada()) {
                            restricciones.apuntanA(catalog.buscarTabla(drop.nombre()))
                                    .forEach(otra -> exigirTabla(actual, otra.getTableName()));
                        }
                    }
                    case "INDEX" -> exigirTabla(actual, restricciones.tablaDelIndice(drop.nombre()).getTableName());
                    case "SCHEMA" -> exigirDueno(actual, null, drop.nombre());
                    case "SEQUENCE" -> exigirDueno(actual, secuencias().duenoDe(drop.nombre()), drop.nombre());
                    case "JOB" -> exigirDueno(actual, jobs.duenoDe(drop.nombre()), drop.nombre());
                    default -> exigirDueno(actual, catalog.duenoDe(drop.nombre()), drop.nombre());
                }
            }

            case Grant grant -> {
                if (!grant.privilegios().contains(Privilege.EXECUTE)) {
                    exigirTabla(actual, grant.tableName());
                } else {
                    exigirDueno(actual, catalog.duenoDe(grant.tableName()), grant.tableName());
                }
            }

            default -> {
                if (!actual.isAdmin()) {
                    throw new SecurityException("Solo un administrador puede hacer esto");
                }
            }
        }

        // Los usuarios viven en parte en el encabezado del archivo: se confirman siempre al momento
        if (sesion.enTransaccion && (stmt instanceof CreateUser || stmt instanceof AlterUser
                || stmt instanceof DropUser || stmt instanceof Grant || stmt instanceof GrantCreate)) {
            throw new IllegalArgumentException("No se pueden administrar usuarios dentro de una transacción");
        }
    }

    private static void exigirCreacion(User usuario, SystemPrivilege privilegio) {
        if (!usuario.puedeCrear(privilegio)) {
            throw new SecurityException(usuario.getNombre() + " no tiene permiso de CREATE " + privilegio);
        }
    }

    private static void exigirDueno(User usuario, String dueno, String objeto) {
        if (!usuario.esDueno(dueno)) {
            throw new SecurityException(usuario.getNombre() + " no es dueño de " + objeto);
        }
    }

    private void exigirTabla(User usuario, String tableName) {

        // El mismo mensaje si no existe: no se revela a quien no es administrador
        if (!usuario.isAdmin()) {
            exigirDueno(usuario, catalog.existeTabla(tableName) ? catalog.buscarTabla(tableName).getDueno() : null, tableName);
        }
    }

    private boolean existe(DropObject drop) {
        return drop.tipo().equals("TABLE") ? catalog.existeTabla(drop.nombre())
                : secuencias().todas().containsKey(drop.nombre().toUpperCase(Locale.ROOT));
    }

    private static boolean devuelveFilas(Statement stmt) {
        return stmt instanceof Select || stmt instanceof SelectParaCambiar || stmt instanceof Show
                || stmt instanceof Modificacion cambio && cambio.getDevolver() != null;
    }

    private void ejecutar(Statement stmt, String sql, Consumer<String> salida) {
        if (devuelveFilas(stmt) || stmt instanceof Explain || stmt instanceof Insert || stmt instanceof Update
                || stmt instanceof Delete || stmt instanceof Call || stmt instanceof Bloque) {
            interprete.ejecutar(stmt, catalog.buscarUsuario(sesion.usuario), sesion.zona, sesion.json, salida);
        } else if (stmt instanceof Export) {
            Exportacion.escribir(catalog, storage, rutinas, catalog.buscarUsuario(sesion.usuario), salida);
        } else {
            salida.accept(administrar(stmt, sql));
        }
    }

    private Secuencias secuencias() {
        return new Secuencias(catalog, storage);
    }

    private Esquemas esquemas() {
        return new Esquemas(catalog, storage);
    }

    private String administrar(Statement stmt, String sql) {

        User actual = catalog.buscarUsuario(sesion.usuario);
        String dueno = actual.isAdmin() ? null : sesion.usuario;

        switch (stmt) {

            case CreateTable create -> {
                Rutinas.impedirSistema(create.tableName());
                if (create.siNoExiste() && catalog.existeTabla(create.tableName())) {
                    return "Ya existe la tabla " + create.tableName();
                }
                restricciones.crearTabla(create, actual);
                return "Tabla creada: " + create.tableName();
            }

            case AgregarColumna nueva -> {
                Rutinas.impedirSistema(nueva.tableName());
                return restricciones.agregarColumna(catalog.buscarTabla(nueva.tableName()), nueva, actual)
                        ? "Tabla modificada: " + nueva.tableName()
                        : "Ya existe la columna " + nueva.columna().getNombre() + " en " + nueva.tableName();
            }

            case QuitarColumna quitar -> {
                Rutinas.impedirSistema(quitar.tableName());
                return restricciones.quitarColumna(catalog.buscarTabla(quitar.tableName()), quitar)
                        ? "Tabla modificada: " + quitar.tableName()
                        : "No existe la columna " + quitar.columna() + " en " + quitar.tableName();
            }

            case AlterTable alter -> {
                Rutinas.impedirSistema(alter.tableName());
                restricciones.agregar(catalog.buscarTabla(alter.tableName()), alter.restriccion(), actual);
                return "Tabla modificada: " + alter.tableName();
            }

            case CreateSchema create -> {

                User nuevo = create.dueno() == null ? actual : catalog.buscarUsuario(normalizar(create.dueno()));

                esquemas().crear(create.nombre(), nuevo.isAdmin() ? null : nuevo.getNombre());
                return "Esquema creado: " + create.nombre();
            }

            case Secuencia secuencia -> {

                if (secuencia.crear()) {
                    secuencias().crear(secuencia.nombre(), secuencia.valor(), secuencia.incremento(), dueno);
                } else {
                    secuencias().reiniciar(secuencia.nombre(), secuencia.valor());
                }

                return "Secuencia " + (secuencia.crear() ? "creada: " : "modificada: ") + secuencia.nombre();
            }

            case CreateJob create -> {
                jobs.crear(create, sql, sesion.usuario, Instant.now());
                return "JOB creado: " + create.nombre();
            }

            case CreateObject create -> {
                rutinas.crear(create, sql, dueno);
                return create.tipo() + " creado: " + create.nombre();
            }

            case DropObject drop -> {

                if (drop.siExiste() && !existe(drop)) {
                    return "No existe " + drop.tipo() + ": " + drop.nombre();
                }

                switch (drop.tipo()) {
                    case "TABLE" -> {
                        Rutinas.impedirSistema(drop.nombre());
                        restricciones.eliminarTabla(catalog.buscarTabla(drop.nombre()), drop.cascada());
                    }
                    case "SCHEMA" -> esquemas().eliminar(drop.nombre());
                    case "INDEX" -> restricciones.eliminarIndice(drop.nombre());
                    case "SEQUENCE" -> secuencias().eliminar(drop.nombre());
                    case "JOB" -> jobs.eliminar(drop.nombre());
                    default -> {
                        rutinas.eliminar(drop);
                        catalog.olvidarEjecucion(drop.nombre());
                    }
                }

                return drop.tipo() + " eliminado: " + drop.nombre();
            }

            case CreateUser create -> {
                String nombre = normalizar(create.nombre());
                char[] password = create.password().toCharArray();
                catalog.crearUsuario(nombre, create.admin(), Credencial.crear(nombre, password));

                if (create.admin()) {
                    pager.ponerRanura(nombre, password);
                }

                return "Usuario creado: " + nombre;
            }

            case AlterUser alter -> {
                String nombre = normalizar(alter.nombre());
                char[] password = alter.password().toCharArray();
                boolean admin = catalog.buscarUsuario(nombre).isAdmin();
                catalog.cambiarCredencial(nombre, Credencial.crear(nombre, password));

                if (admin) {
                    cambiarRanura(nombre, password);
                }

                return "Contraseña cambiada: " + nombre;
            }

            case DropUser drop -> {

                String nombre = normalizar(drop.nombre());

                // Así siempre queda al menos un administrador
                if (nombre.equals(sesion.usuario)) {
                    throw new IllegalArgumentException("No puedes eliminar tu propio usuario");
                }

                if (jobs.tieneJobs(nombre)) {
                    throw new IllegalArgumentException("El usuario '" + nombre + "' tiene jobs: elimínalos antes");
                }

                boolean admin = catalog.buscarUsuario(nombre).isAdmin();
                catalog.eliminarUsuario(nombre);

                if (admin) {
                    cambiarRanura(nombre, null);
                }

                return "Usuario eliminado: " + nombre;
            }

            case Grant grant -> {

                // Solo lo ven los administradores
                if (Set.of(Registro.TABLA, Registro.LLAVES).contains(normalizar(grant.tableName()))) {
                    throw new IllegalArgumentException("No se pueden dar permisos sobre " + grant.tableName());
                }

                String nombre = normalizar(grant.usuario());

                if (!grant.privilegios().contains(Privilege.EXECUTE)) {
                    catalog.buscarTabla(grant.tableName());
                } else if (!rutinas.existe(grant.tableName())) {
                    throw new IllegalArgumentException("No existe el programa " + grant.tableName());
                }

                catalog.cambiarPrivilegios(nombre, grant.conceder(), grant.privilegios(), grant.tableName());
                return (grant.conceder() ? "Permisos concedidos a: " : "Permisos revocados a: ") + nombre;
            }

            case GrantCreate grant -> {
                String nombre = normalizar(grant.usuario());
                catalog.cambiarCreacion(nombre, grant.conceder(), grant.privilegios());
                return (grant.conceder() ? "Permisos concedidos a: " : "Permisos revocados a: ") + nombre;
            }

            default -> throw new IllegalArgumentException("Instrucción no soportada");
        }
    }

    private static String normalizar(String nombre) {
        return nombre.toUpperCase(Locale.ROOT);
    }

    // Una transacción sin confirmar se pierde
    @Override
    public void close() {

        if (cerrado) {
            return;
        }

        cerrado = true;

        // Esperar a que termine la instrucción en curso; si tarda demasiado, el WAL evita que se dañe algo
        if (local == null || !local.isExclusiva()) {
            try {
                turno.tryAcquire(ESPERA_TURNO, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        local = null;

        try (registro) {
            pager.close();
        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo cerrar el registro de consultas", e);
        }
    }
}
