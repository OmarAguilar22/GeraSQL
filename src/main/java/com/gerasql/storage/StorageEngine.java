package com.gerasql.storage;

import com.gerasql.catalog.Catalog;
import com.gerasql.catalog.Index;
import com.gerasql.catalog.TableSchema;
import com.gerasql.parser.dto.Column;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

public class StorageEngine {

    // Una fila viva y su posición en disco
    public record Ubicacion(int pageId, int slot, Row fila) {
    }

    // Páginas con hueco que se prueban antes de añadir una nueva
    private static final int MAX_INTENTOS = 20;

    // Con menos espacio libre no vale la pena recordarla
    private static final int HUECO_UTIL = Page.SIZE / 8;

    // Página de un valor que no cabe en su fila: cuántos bytes tiene, la siguiente y los datos
    private static final int DATOS_FUERA = 12;

    private final Catalog catalog;

    private final Paginas paginas;

    private final ArbolB arbol;

    // Primera página de la tabla -> páginas con hueco y cuánto. Solo son pistas: al insertar se comprueba. Solo en memoria
    // Lo comparten todas las transacciones
    private final Map<Integer, Map<Integer, Integer>> espacioLibre;

    // Páginas que esta transacción añadió -> primera de su tabla. Hasta que confirme no se anota su espacio libre:
    // para las demás transacciones esas páginas no existen
    private Map<Integer, Integer> paginasNuevas = new HashMap<>();
    private Map<Integer, Integer> nuevasAntes;

    private Transaccion transaccion = new Transaccion(new Transaccion.Bloqueos(), true);

    private final Registro registro;

    public StorageEngine(Catalog catalog, Paginas paginas, Registro registro) {
        this(catalog, paginas, registro, new HashMap<>());
    }

    public StorageEngine(Catalog catalog, Paginas paginas, Registro registro, Map<Integer, Map<Integer, Integer>> espacioLibre) {
        this.espacioLibre = espacioLibre;
        this.catalog = catalog;
        this.registro = registro;
        this.paginas = paginas;
        arbol = new ArbolB(paginas, catalog::tomarPagina, catalog::liberarPagina);
    }

    public void setTransaccion(Transaccion transaccion) {
        this.transaccion = transaccion;
    }

    // Al confirmar. Lo que añadió ya lo ven las demás
    public void confirmada() {
        paginasNuevas.forEach((pageId, primera) -> {
            Map<Integer, Integer> libres = espacioLibre.get(primera);
            int libre = paginas.pagina(pageId).espacioLibre();
            if (libres != null && libre >= HUECO_UTIL) {
                libres.put(pageId, libre);
            }
        });
        paginasNuevas.clear();
    }

    // Al deshacer todos sus cambios
    public void revertida() {
        paginasNuevas.clear();
    }

    public void marcar() {
        nuevasAntes = new HashMap<>(paginasNuevas);
    }

    public void volverAMarca() {
        paginasNuevas = nuevasAntes;
    }

    // Vuelve a hacer los cambios de la transacción, que ya no están en sus páginas
    public void reaplicar() {

        Map<String, List<Transaccion.Cambio>> porTabla = new LinkedHashMap<>();
        transaccion.sacarCambios().forEach(c -> porTabla.computeIfAbsent(c.tabla(), t -> new ArrayList<>()).add(c));

        porTabla.forEach((tabla, cambios) -> {

            TableSchema schema = catalog.buscarTabla(tabla);
            List<Transaccion.Cambio> modificadas = cambios.stream()
                    .filter(c -> c.confirmada() != null && c.valores() != null).toList();

            // En este orden ninguna clave única choca con otra que ya no estará
            eliminar(schema, cambios.stream().filter(c -> c.valores() == null).map(Transaccion.Cambio::confirmada).toList());
            actualizar(schema, modificadas.stream().map(Transaccion.Cambio::confirmada).toList(),
                    modificadas.stream().map(Transaccion.Cambio::valores).toList());
            cambios.stream().filter(c -> c.confirmada() == null).forEach(c -> insertar(schema, c.valores()));
        });
    }

    // Para SELECT ... FOR UPDATE
    public void bloquear(List<Ubicacion> filas) {
        filas.forEach(transaccion::bloquearFila);
    }

    // false si la tiene bloqueada otra transacción
    public boolean estaLibre(Ubicacion fila) {
        try {
            transaccion.comprobarFila(fila);
            return true;
        } catch (Transaccion.Ocupado e) {
            return false;
        }
    }

    // La fila con esta clave no se debe borrar mientras dure la transacción: otra que inserta apunta a ella
    public void bloquearReferencia(Index indice, List<Object> clave) {
        transaccion.bloquear(claveUnica(indice, clave), true);
    }

    private record ClaveUnica(int raiz, ByteBuffer clave) {
    }

    private static ClaveUnica claveUnica(Index indice, List<Object> clave) {
        return new ClaveUnica(indice.raiz(), ByteBuffer.wrap(codificar(indice, clave, null)));
    }

    // Otra transacción no puede poner ni quitar la misma clave hasta que esta termine
    private void bloquearClave(Index indice, List<Object> valores) {

        if (!indice.unico()) {
            return;
        }

        List<Object> clave = indice.clave(valores);

        if (!clave.contains(null)) {
            transaccion.bloquear(claveUnica(indice, clave), false);
        }
    }

    public void eliminarTabla(TableSchema schema) {

        espacioLibre.remove(schema.getFirstPageId());
        paginasNuevas.values().removeIf(primera -> primera == schema.getFirstPageId());
        schema.getIndices().forEach(this::eliminarIndice);

        if (schema.getColumnas().stream().anyMatch(c -> Tipos.esVariable(c.getTipo()))) {
            for (int pageId = schema.getFirstPageId(); pageId != -1; pageId = paginas.pagina(pageId).getNextPageId()) {
                for (int slot = 0; slot < paginas.pagina(pageId).getNumSlots(); slot++) {
                    liberarFuera(schema, paginas.pagina(pageId).leer(slot));
                }
            }
        }

        catalog.eliminarTabla(schema);
    }

    // Filas que tiene la tabla, a partir de sus páginas y de cuántas hay en la primera
    public long estimarFilas(TableSchema schema) {

        if (schema.getTableName().equals(Registro.TABLA)) {
            return registro.estimarFilas();
        }

        return Math.max(1, (long) schema.getPaginas() * paginas.pagina(schema.getFirstPageId()).getNumSlots());
    }

    // =====================================
    // FILAS
    // =====================================

    public static void validar(TableSchema schema, List<Object> valores) {

        List<Column> columnas = schema.getColumnas();

        // Verificar cantidad de valores
        if (valores.size() != columnas.size()) {

            throw new IllegalArgumentException(
                    "Cantidad incorrecta de valores. Se esperaban "
                            + columnas.size() + " y se recibieron "
                            + valores.size()
            );
        }

        // Validar tipos
        for (int k = 0; k < columnas.size(); k++) {
            validarTipo(columnas.get(k), valores.get(k));
        }
    }

    public static void validarTipo(Column columna, Object valor) {
        if (valor != null && !Tipos.de(valor).equals(columna.getTipo())) {
            throw new IllegalArgumentException(
                    "La columna " + columna.getNombre()
                            + " requiere " + columna.getTipo()
            );
        }
    }

    public static void validarNulos(TableSchema schema, List<Object> valores) {
        for (int k : schema.getNoNulas()) {
            if (valores.get(k) == null) {
                throw new IllegalArgumentException(
                        "La columna " + schema.getColumnas().get(k).getNombre() + " no admite NULL"
                );
            }
        }
    }

    public void insertar(TableSchema schema, List<Object> valores) {

        validar(schema, valores);
        validarNulos(schema, valores);

        for (Index indice : schema.getIndices()) {
            bloquearClave(indice, valores);
            comprobarUnico(schema, indice, valores);
        }

        Ubicacion ubicacion = guardar(schema, valores, -1);

        schema.getIndices().forEach(indice -> indexar(indice, ubicacion));
        transaccion.anotar(schema.getTableName(), null, ubicacion);
    }

    // nuevas tiene los valores de cada ubicación, en el mismo orden
    public void actualizar(TableSchema schema, List<Ubicacion> ubicaciones, List<List<Object>> nuevas) {

        for (List<Object> valores : nuevas) {
            validar(schema, valores);
            validarNulos(schema, valores);
        }

        // Quitar primero todas las claves que cambian: "SET id = id + 1" no debe chocar consigo mismo
        for (int i = 0; i < ubicaciones.size(); i++) {

            transaccion.bloquearFila(ubicaciones.get(i));

            for (Index indice : schema.getIndices()) {
                if (cambia(indice, ubicaciones.get(i), nuevas.get(i))) {
                    bloquearClave(indice, ubicaciones.get(i).fila().getValores());
                    bloquearClave(indice, nuevas.get(i));
                    desindexar(indice, ubicaciones.get(i));
                }
            }
        }

        for (int i = 0; i < ubicaciones.size(); i++) {

            Ubicacion vieja = ubicaciones.get(i);
            List<Object> valores = nuevas.get(i);

            for (Index indice : schema.getIndices()) {
                if (cambia(indice, vieja, valores)) {
                    comprobarUnico(schema, indice, valores);
                }
            }

            borrar(schema, vieja);

            Ubicacion nueva = guardar(schema, valores, vieja.pageId());
            boolean movida = nueva.pageId() != vieja.pageId() || nueva.slot() != vieja.slot();

            for (Index indice : schema.getIndices()) {
                if (cambia(indice, vieja, valores)) {
                    indexar(indice, nueva);
                } else if (movida) {
                    desindexar(indice, vieja);
                    indexar(indice, nueva);
                }
            }

            transaccion.anotar(schema.getTableName(), vieja, nueva);
        }
    }

    private static boolean cambia(Index indice, Ubicacion vieja, List<Object> valores) {
        return !indice.clave(vieja.fila().getValores()).equals(indice.clave(valores));
    }

    public void eliminar(TableSchema schema, List<Ubicacion> ubicaciones) {
        for (Ubicacion ubicacion : ubicaciones) {
            transaccion.bloquearFila(ubicacion);
            schema.getIndices().forEach(indice -> bloquearClave(indice, ubicacion.fila().getValores()));
            schema.getIndices().forEach(indice -> desindexar(indice, ubicacion));
            borrar(schema, ubicacion);
            transaccion.anotar(schema.getTableName(), ubicacion, null);
        }
    }

    private void borrar(TableSchema schema, Ubicacion ubicacion) {

        paginas.aliviar();

        Page pagina = paginas.modificable(ubicacion.pageId());

        liberarFuera(schema, pagina.leer(ubicacion.slot()));
        pagina.borrar(ubicacion.slot());
        anotarEspacio(schema, ubicacion.pageId(), pagina);
    }

    public List<Ubicacion> filasDePagina(TableSchema schema, int pageId) {

        Page pagina = paginas.pagina(pageId);
        List<Ubicacion> filas = new ArrayList<>();

        for (int slot = 0; slot < pagina.getNumSlots(); slot++) {

            byte[] bytes = pagina.leer(slot);

            if (bytes != null) {
                filas.add(ubicar(schema, pageId, slot, bytes));
            }
        }

        return filas;
    }

    // -1 si es la última
    public int paginaSiguiente(int pageId) {
        return paginas.pagina(pageId).getNextPageId();
    }

    public List<Ubicacion> recorrer(TableSchema schema) {
        List<Ubicacion> filas = new ArrayList<>();
        filas(schema).forEach(filas::add);
        return filas;
    }

    // Todas las filas vivas, leyendo una página cada vez
    public Iterable<Ubicacion> filas(TableSchema schema) {

        // Su tabla está vacía: solo sirve para que se pueda consultar
        if (schema.getTableName().equals(Registro.TABLA)) {
            return registro.filas();
        }

        return () -> new Iterator<>() {

            private int pageId = schema.getFirstPageId();
            private int slot;
            private Ubicacion siguiente;

            @Override
            public boolean hasNext() {

                while (siguiente == null && pageId != -1) {

                    Page pagina = paginas.pagina(pageId);

                    if (slot == pagina.getNumSlots()) {
                        pageId = pagina.getNextPageId();
                        slot = 0;
                        continue;
                    }

                    byte[] bytes = pagina.leer(slot);

                    if (bytes != null) {
                        siguiente = ubicar(schema, pageId, slot, bytes);
                    }

                    slot++;
                }

                return siguiente != null;
            }

            @Override
            public Ubicacion next() {

                if (!hasNext()) {
                    throw new NoSuchElementException();
                }

                Ubicacion actual = siguiente;
                siguiente = null;

                return actual;
            }
        };
    }

    private Ubicacion ubicar(TableSchema schema, int pageId, int slot, byte[] bytes) {
        return new Ubicacion(pageId, slot, RowSerializer.deserializar(bytes, schema.getColumnas(), this::leerFuera));
    }

    // Prueba primero en la página preferida (-1 si no hay), luego en la última y en las que tienen hueco,
    // y si no cabe en ninguna enlaza una nueva
    private Ubicacion guardar(TableSchema schema, List<Object> valores, int preferida) {

        paginas.aliviar();

        byte[] fila = RowSerializer.serializar(valores, this::guardarFuera);
        Set<Integer> candidatas = new LinkedHashSet<>();

        if (preferida != -1) {
            candidatas.add(preferida);
        }

        candidatas.add(schema.getLastPageId());

        for (Map.Entry<Integer, Integer> hueco : espacioLibre(schema).entrySet()) {

            if (candidatas.size() > MAX_INTENTOS) {
                break;
            }

            if (hueco.getValue() >= Page.espacioRequerido(fila)) {
                candidatas.add(hueco.getKey());
            }
        }

        for (int pageId : candidatas) {

            if (paginas.pagina(pageId).espacioLibre() < Page.espacioRequerido(fila)) {
                continue;
            }

            Page pagina = paginas.modificable(pageId);
            int slot = pagina.insertar(fila);

            anotarEspacio(schema, pageId, pagina);

            return new Ubicacion(pageId, slot, new Row(valores));
        }

        int pageId = catalog.agregarPagina(schema);

        paginasNuevas.put(pageId, schema.getFirstPageId());

        return new Ubicacion(pageId, paginas.modificable(pageId).insertar(fila), new Row(valores));
    }

    private void anotarEspacio(TableSchema schema, int pageId, Page pagina) {
        if (paginasNuevas.containsKey(pageId)) {
            return;
        }

        if (pagina.espacioLibre() >= HUECO_UTIL) {
            espacioLibre(schema).put(pageId, pagina.espacioLibre());
        } else {
            espacioLibre(schema).remove(pageId);
        }
    }

    // Se construye recorriendo la tabla la primera vez que se modifica
    private Map<Integer, Integer> espacioLibre(TableSchema schema) {

        Map<Integer, Integer> libres = espacioLibre.get(schema.getFirstPageId());

        if (libres == null) {

            libres = new LinkedHashMap<>();
            espacioLibre.put(schema.getFirstPageId(), libres);

            for (int id = schema.getFirstPageId(); id != -1; id = paginas.pagina(id).getNextPageId()) {

                int libre = paginas.pagina(id).espacioLibre();

                if (libre >= HUECO_UTIL && !paginasNuevas.containsKey(id)) {
                    libres.put(id, libre);
                }
            }
        }

        return libres;
    }

    // =====================================
    // VALORES QUE NO CABEN EN SU FILA
    // =====================================

    private int guardarFuera(byte[] valor) {

        int siguiente = -1;
        int capacidad = Page.SIZE - DATOS_FUERA;

        // Desde el final, para conocer siempre la siguiente
        for (int inicio = (valor.length - 1) / capacidad * capacidad; inicio >= 0; inicio -= capacidad) {

            int cantidad = Math.min(capacidad, valor.length - inicio);
            int pageId = catalog.tomarPagina();
            Page pagina = paginas.modificable(pageId);

            pagina.setNextPageId(siguiente);
            pagina.getDatos().putInt(0, cantidad).put(DATOS_FUERA, valor, inicio, cantidad);
            siguiente = pageId;
        }

        return siguiente;
    }

    private byte[] leerFuera(int primera) {

        ByteArrayOutputStream valor = new ByteArrayOutputStream();

        for (int id = primera; id != -1; id = paginas.pagina(id).getNextPageId()) {
            Page pagina = paginas.pagina(id);
            valor.write(pagina.bytes(), DATOS_FUERA, pagina.getDatos().getInt(0));
        }

        return valor.toByteArray();
    }

    // fila es null si el slot está vacío
    private void liberarFuera(TableSchema schema, byte[] fila) {

        if (fila == null) {
            return;
        }

        List<Integer> primeras = new ArrayList<>();

        RowSerializer.deserializar(fila, schema.getColumnas(), primera -> {
            primeras.add(primera);
            return new byte[0];
        });

        for (int primera : primeras) {
            for (int id = primera; id != -1; ) {
                int siguiente = paginas.pagina(id).getNextPageId();
                catalog.liberarPagina(id);
                id = siguiente;
            }
        }
    }

    // =====================================
    // ÍNDICES
    // =====================================

    // clave tiene los valores en el orden de las columnas del índice
    public List<Ubicacion> buscar(TableSchema schema, Index indice, List<Object> clave) {
        List<Ubicacion> filas = new ArrayList<>();
        rango(schema, indice, clave, null, null).forEach(filas::add);
        return filas;
    }

    // Filas en el orden del índice cuyas primeras columnas valen iguales y la siguiente está entre desde y hasta,
    // incluidos; null si no hay límite. Puede devolver alguna de más si un texto es muy largo: hay que comprobarlas
    public Iterable<Ubicacion> rango(TableSchema schema, Index indice, List<Object> iguales, Object desde, Object hasta) {

        byte[] minimo = codificar(indice, iguales, desde);
        byte[] maximo = codificar(indice, iguales, hasta);

        return () -> {

            Iterator<byte[]> claves = arbol.rango(indice.raiz(), minimo, maximo);

            return new Iterator<>() {

                @Override
                public boolean hasNext() {
                    return claves.hasNext();
                }

                @Override
                public Ubicacion next() {

                    byte[] clave = claves.next();
                    ByteBuffer posicion = ByteBuffer.wrap(clave, clave.length - 6, 6);
                    int pageId = posicion.getInt();
                    int slot = posicion.getShort();

                    return ubicar(schema, pageId, slot, paginas.pagina(pageId).leer(slot));
                }
            };
        };
    }

    // Reescribe las filas. Los índices que la usaban se pierden
    public void quitarColumna(TableSchema schema, int k) {

        List<Index> quedan = schema.getIndices().stream().filter(i -> !i.columnas().contains(k))
                .map(i -> new Index(i.nombre(), i.unico(), i.primario(),
                        i.columnas().stream().map(c -> TableSchema.sinColumna(c, k)).toList(), -1, i.ruta())).toList();

        reescribir(schema, quedan, () -> schema.quitarColumna(k), valores -> valores.remove(k));
    }

    // convertir da el valor nuevo de cada fila a partir del viejo
    public void cambiarTipo(TableSchema schema, int k, Column nueva, UnaryOperator<Object> convertir) {
        reescribir(schema, List.copyOf(schema.getIndices()), () -> schema.cambiarColumna(k, nueva),
                valores -> valores.set(k, convertir.apply(valores.get(k))));
    }

    // cambio modifica las columnas, y cambiarFila los valores de cada fila
    private void reescribir(TableSchema schema, List<Index> indices, Runnable cambio, Consumer<List<Object>> cambiarFila) {

        List<Ubicacion> filas = recorrer(schema);

        schema.getIndices().forEach(this::eliminarIndice);
        schema.getIndices().clear();
        filas.forEach(fila -> borrar(schema, fila));
        cambio.run();

        for (Ubicacion fila : filas) {
            List<Object> valores = new ArrayList<>(fila.fila().getValores());
            cambiarFila.accept(valores);
            validar(schema, valores);
            validarNulos(schema, valores);
            guardar(schema, valores, fila.pageId());
        }

        for (Index i : indices) {
            schema.getIndices().add(crearIndice(schema, i.nombre(), i.unico(), i.primario(), i.columnas(), i.ruta()));
        }
    }

    // Crea el índice con las filas que ya existan, y comprueba que no tengan claves repetidas
    public Index crearIndice(
            TableSchema schema, String nombre, boolean unico, boolean primario, List<Integer> columnas, Index.Ruta ruta
    ) {

        for (int columna : columnas) {
            if (schema.getColumnas().get(columna).getTipo().equals("JSON") != (ruta != null)) {
                throw new IllegalArgumentException(ruta == null
                        ? "Una columna JSON no puede tener índice ni clave, pero un campo suyo sí: (columna ->> 'campo')"
                        : "El índice " + nombre + " necesita una columna JSON");
            }
        }

        Index indice = new Index(nombre, unico, primario, columnas, arbol.crear(), ruta);

        for (Ubicacion ubicacion : filas(schema)) {
            comprobarUnico(schema, indice, ubicacion.fila().getValores());
            indexar(indice, ubicacion);
        }

        return indice;
    }

    public void eliminarIndice(Index indice) {
        arbol.eliminar(indice.raiz());
    }

    public static List<Object> clave(List<Integer> columnas, List<Object> valores) {

        List<Object> clave = new ArrayList<>();

        for (int columna : columnas) {
            clave.add(valores.get(columna));
        }

        return clave;
    }

    // limite es el de un rango, o null
    private static byte[] codificar(Index indice, List<Object> valores, Object limite) {

        ByteArrayOutputStream salida = new ByteArrayOutputStream();
        int maximo = Tipos.maximoClave(indice.columnas().size());

        for (Object valor : valores) {
            Tipos.escribirClave(salida, valor, maximo, false);
        }

        if (limite != null) {
            Tipos.escribirClave(salida, limite, maximo, true);
        }

        return salida.toByteArray();
    }

    // La posición al final distingue las filas con la misma clave
    private static byte[] entrada(Index indice, Ubicacion ubicacion) {

        byte[] clave = codificar(indice, indice.clave(ubicacion.fila().getValores()), null);

        return ByteBuffer.allocate(clave.length + 6).put(clave)
                .putInt(ubicacion.pageId()).putShort((short) ubicacion.slot()).array();
    }

    private void indexar(Index indice, Ubicacion ubicacion) {
        paginas.aliviar();
        arbol.insertar(indice.raiz(), entrada(indice, ubicacion));
    }

    private void desindexar(Index indice, Ubicacion ubicacion) {
        arbol.borrar(indice.raiz(), entrada(indice, ubicacion));
    }

    // Como en SQL, una clave con algún NULL nunca se repite
    private void comprobarUnico(TableSchema schema, Index indice, List<Object> valores) {

        if (!indice.unico()) {
            return;
        }

        List<Object> clave = indice.clave(valores);

        if (clave.contains(null)) {
            return;
        }

        byte[] buscada = codificar(indice, clave, null);

        if (arbol.rango(indice.raiz(), buscada, buscada).hasNext()) {
            throw new IllegalArgumentException(
                    "Valor repetido " + clave + " en " + schema.getTableName() + " (" + indice.nombre() + ")"
            );
        }
    }
}
