package com.gerasql.interprete;

import com.gerasql.catalog.Index;
import com.gerasql.catalog.TableSchema;
import com.gerasql.parser.dto.Expression;
import com.gerasql.storage.Row;
import com.gerasql.storage.StorageEngine;
import com.gerasql.storage.StorageEngine.Ubicacion;
import com.gerasql.storage.Tipos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

// Decide en qué orden leer las tablas de una consulta y cómo buscar en cada una.
// shortcut: supone que una igualdad deja una de cada 10 filas y un rango una de cada 3;
// guardar estadísticas de cada columna cuando elija mal en una consulta real
class Planificador {

    private static final double IGUALDAD = 0.1;
    private static final double RANGO = 0.33;

    // "campo operador valor". campo es la posición de una columna o un Index.Campo, como en Index.campos(). usadas son las otras tablas de las que depende el valor
    record Comparacion(
            Ambito.Fuente fuente, Object campo, String operador, Supplier<Object> valor, Set<Ambito.Fuente> usadas
    ) {
    }

    // Una de las condiciones unidas por AND
    record Filtro(Supplier<Object> valor, Set<Ambito.Fuente> usadas, List<Comparacion> comparaciones) {
    }

    // externa: es la derecha de un LEFT o FULL JOIN, y on decide si hay coincidencia.
    // conserva: lo es de un RIGHT o FULL JOIN
    record Tabla(Ambito.Fuente fuente, TableSchema schema, boolean externa, boolean conserva, List<Filtro> on,
                 Derivada derivada) {

        Tabla(Ambito.Fuente fuente, TableSchema schema, boolean externa, boolean conserva, List<Filtro> on) {
            this(fuente, schema, externa, conserva, on, null);
        }
    }

    // Una consulta en el FROM. depende son las tablas que usa si es LATERAL; fija, si siempre da las mismas filas
    record Derivada(Supplier<List<Row>> filas, Set<Ambito.Fuente> depende, boolean fija) {
    }

    // Un paso del recorrido: leer una tabla y quedarse con las filas que cumplen.
    // todas es null si no hay que añadir después las filas que no coincidieron
    record Nivel(
            Ambito.Fuente fuente, boolean externa, Supplier<Iterable<Ubicacion>> acceso,
            List<Supplier<Object>> on, List<Supplier<Object>> despues, Supplier<Iterable<Ubicacion>> todas
    ) {
    }

    // entera: lee todas las filas de la primera tabla
    record Plan(List<Nivel> niveles, boolean ordenado, boolean entera, List<String> texto) {
    }

    // coste y filas son por cada vez que se usa; preparacion se paga una sola vez
    private record Acceso(
            Supplier<Iterable<Ubicacion>> filas, double preparacion, double coste, double cantidad,
            boolean ordenado, String texto
    ) {
    }

    private final StorageEngine storage;

    Planificador(StorageEngine storage) {
        this.storage = storage;
    }

    // orden: columnas por las que ordenar si todas son de una tabla, se quieren en ascendente y su índice lo permite;
    // vacía si no. pocas: solo se leerán las primeras filas
    Plan planificar(
            List<Tabla> tablas, List<Filtro> where, boolean repetida,
            Ambito.Fuente fuenteOrden, List<Integer> orden, boolean pocas
    ) {

        // Hasta el último RIGHT o FULL JOIN no se puede aplicar el WHERE: quitar antes una fila haría
        // parecer que la otra tabla no tenía coincidencia
        int ultima = -1;

        for (int k = 0; k < tablas.size(); k++) {
            ultima = tablas.get(k).conserva() ? k : ultima;
        }

        boolean reordenar = ultima == -1 && tablas.stream().noneMatch(Tabla::externa);
        List<Filtro> pendientes = new ArrayList<>();

        // Sin LEFT JOIN, una condición vale lo mismo en ON que en WHERE
        if (reordenar) {
            tablas.forEach(t -> pendientes.addAll(t.on()));
        }

        pendientes.addAll(where);

        List<Tabla> restantes = new ArrayList<>(tablas);
        Set<Ambito.Fuente> leidas = new HashSet<>();
        List<Nivel> niveles = new ArrayList<>();
        List<String> texto = new ArrayList<>();
        double filas = 1;
        boolean ordenado = false;
        boolean entera = false;

        while (!restantes.isEmpty()) {

            Tabla mejor = null;
            Acceso elegido = null;
            double menor = Double.MAX_VALUE;

            boolean conWhere = niveles.size() >= ultima;

            for (Tabla tabla : reordenar ? restantes : restantes.subList(0, 1)) {

                if (tabla.derivada() != null && !leidas.containsAll(tabla.derivada().depende())) {
                    continue;
                }

                boolean soloOn = tabla.externa() || tabla.conserva() || !conWhere;
                List<Filtro> utiles = new ArrayList<>(soloOn ? tabla.on() : pendientes);

                if (!reordenar && !soloOn) {
                    utiles.addAll(tabla.on());
                }

                boolean primera = niveles.isEmpty();

                Acceso acceso = elegir(
                        tabla, utiles, leidas, filas, repetida || !primera,
                        primera && tabla.fuente() == fuenteOrden ? orden : List.of(), pocas && tablas.size() == 1
                );

                // Lo que cuesta leerla, más las filas que obligará a combinar con las demás
                double total = acceso.preparacion() + filas * acceso.coste() + filas * acceso.cantidad();

                if (total < menor) {
                    menor = total;
                    mejor = tabla;
                    elegido = acceso;
                }
            }

            if (niveles.isEmpty()) {
                ordenado = elegido.ordenado() && ultima == -1;
                entera = elegido.texto().startsWith("toda la tabla");
            }

            Tabla elegida = mejor;
            restantes.remove(mejor);
            leidas.add(mejor.fuente());
            filas = Math.max(1, filas * elegido.cantidad());
            texto.add(mejor.fuente().alias + ": " + elegido.texto() + ", unas "
                    + Math.max(1, Math.round(elegido.cantidad())) + " filas" + (niveles.isEmpty() ? "" : " por cada anterior")
                    + (mejor.conserva() ? ", y al final las que no coincidan" : ""));

            // Cada condición se comprueba en cuanto se conocen todas sus tablas
            List<Supplier<Object>> despues = new ArrayList<>();

            pendientes.removeIf(filtro -> {
                boolean lista = conWhere && leidas.containsAll(filtro.usadas());
                if (lista) {
                    despues.add(filtro.valor());
                }
                return lista;
            });

            niveles.add(new Nivel(
                    mejor.fuente(), mejor.externa(), elegido.filas(),
                    reordenar ? List.of() : mejor.on().stream().map(Filtro::valor).toList(), despues,
                    !mejor.conserva() ? null : mejor.derivada() == null ? todas(mejor.schema())
                            : () -> ubicaciones(elegida.derivada())
            ));
        }

        return new Plan(niveles, ordenado, entera, texto);
    }

    private Supplier<Iterable<Ubicacion>> todas(TableSchema schema) {
        return () -> storage.filas(schema);
    }

    private Acceso elegir(
            Tabla tabla, List<Filtro> filtros, Set<Ambito.Fuente> leidas, double veces, boolean repetida,
            List<Integer> orden, boolean pocas
    ) {

        if (tabla.derivada() != null) {
            return elegirDerivada(tabla, filtros, leidas);
        }

        TableSchema schema = tabla.schema();
        double total = storage.estimarFilas(schema);
        double quedan = total;

        Map<Object, Supplier<Object>> iguales = new HashMap<>();
        Map<Object, Supplier<Object>> minimos = new HashMap<>();
        Map<Object, Supplier<Object>> maximos = new HashMap<>();

        for (Filtro filtro : filtros) {
            for (Comparacion c : filtro.comparaciones()) {

                if (c.fuente() != tabla.fuente() || !leidas.containsAll(c.usadas())) {
                    continue;
                }

                // LIKE 'abc%': los dos límites del rango son el mismo prefijo
                if (c.operador().equals("LIKE")) {
                    if (minimos.putIfAbsent(c.campo(), c.valor()) == null | maximos.putIfAbsent(c.campo(), c.valor()) == null) {
                        quedan *= RANGO * RANGO;
                    }
                    continue;
                }

                Map<Object, Supplier<Object>> destino = switch (c.operador()) {
                    case "=" -> iguales;
                    case ">", ">=" -> minimos;
                    default -> maximos;
                };

                if (destino.putIfAbsent(c.campo(), c.valor()) == null) {
                    quedan *= destino == iguales ? IGUALDAD : RANGO;
                }
            }
        }

        Acceso mejor = new Acceso(
                () -> storage.filas(schema), 0, total, quedan, false, "toda la tabla"
        );

        // Si se va a repetir, leerla una vez y buscar en memoria
        if (repetida) {

            Supplier<List<Ubicacion>> leidasUnaVez = unaVez(() -> storage.recorrer(schema));

            mejor = new Acceso(leidasUnaVez::get, total, total * 0.5, quedan, false, "toda la tabla, en memoria");

            Integer columna = (Integer) iguales.keySet().stream().filter(Integer.class::isInstance).findFirst().orElse(null);

            if (columna != null) {

                Supplier<Map<Object, List<Ubicacion>>> tablaHash = unaVez(() -> agrupar(leidasUnaVez.get(), columna));

                mejor = new Acceso(() -> {
                    Object buscado = iguales.get(columna).get();
                    return buscado == null ? List.of() : tablaHash.get().getOrDefault(Tipos.llave(buscado), List.of());
                }, total * 1.5, 1, Math.min(quedan, Math.max(1, total * IGUALDAD)), false,
                        "tabla hash por " + nombre(schema, columna));
            }
        }

        double menor = mejor.preparacion() + veces * (mejor.coste() + mejor.cantidad());

        for (Index indice : schema.getIndices()) {

            List<?> columnas = indice.campos();
            int n = 0;

            while (n < columnas.size() && iguales.containsKey(columnas.get(n))) {
                n++;
            }

            Object siguiente = n < columnas.size() ? columnas.get(n) : null;
            Supplier<Object> minimo = minimos.get(siguiente);
            Supplier<Object> maximo = maximos.get(siguiente);
            boolean ordenado = !orden.isEmpty() && n + orden.size() <= columnas.size()
                    && columnas.subList(n, n + orden.size()).equals(orden);

            if (n == 0 && minimo == null && maximo == null && !(ordenado && pocas)) {
                continue;
            }

            boolean exacta = indice.unico() && n == columnas.size();
            double cantidad = exacta ? 1 : Math.max(1, total * Math.pow(IGUALDAD, n)
                    * (minimo == null ? 1 : RANGO) * (maximo == null ? 1 : RANGO));

            // Cada fila se busca por separado: sale más cara que al leer la tabla seguida.
            // Con pocas filas y ya en orden, no hará falta llegar al final
            double coste = 3 + 2 * (ordenado && pocas ? Math.min(cantidad, 20) : cantidad);
            double precio = veces * (coste + Math.min(cantidad, quedan));

            if (precio >= menor) {
                continue;
            }

            menor = precio;

            List<Supplier<Object>> prefijo = columnas.subList(0, n).stream().map(iguales::get).toList();

            mejor = new Acceso(() -> {

                List<Object> clave = new ArrayList<>();

                for (Supplier<Object> valor : prefijo) {
                    clave.add(valor.get());
                }

                Object desde = minimo == null ? null : minimo.get();
                Object hasta = maximo == null ? null : maximo.get();

                // Comparar con NULL no se cumple nunca
                return clave.contains(null) || minimo != null && desde == null || maximo != null && hasta == null
                        ? List.of()
                        : storage.rango(schema, indice, clave, desde, hasta);

            }, 0, coste, Math.min(cantidad, Math.max(1, quedan)), ordenado,
                    "índice " + indice.nombre() + (n == 0 && minimo == null && maximo == null ? " completo, ya en orden"
                            : " por " + String.join(", ", nombres(schema, columnas.subList(0, n
                            + (minimo == null && maximo == null ? 0 : 1))))));
        }

        return mejor;
    }

    // shortcut: supone 1000 filas, o 10 si es LATERAL: estimarlas con el plan de la consulta si elige mal
    private Acceso elegirDerivada(Tabla tabla, List<Filtro> filtros, Set<Ambito.Fuente> leidas) {

        Derivada derivada = tabla.derivada();

        if (!derivada.fija()) {
            return new Acceso(() -> ubicaciones(derivada), 0, 100, 10, false, "subconsulta");
        }

        Supplier<List<Ubicacion>> filas = unaVez(() -> ubicaciones(derivada));

        for (Filtro filtro : filtros) {
            for (Comparacion c : filtro.comparaciones()) {
                if (c.fuente() == tabla.fuente() && c.operador().equals("=") && c.campo() instanceof Integer columna
                        && !c.usadas().isEmpty() && leidas.containsAll(c.usadas())) {

                    Supplier<Map<Object, List<Ubicacion>>> porValor = unaVez(() -> agrupar(filas.get(), columna));

                    return new Acceso(() -> {
                        Object buscado = c.valor().get();
                        return buscado == null ? List.of() : porValor.get().getOrDefault(Tipos.llave(buscado), List.of());
                    }, 1500, 1, 10, false, "subconsulta, tabla hash por " + tabla.fuente().columnas.get(columna).getNombre());
                }
            }
        }

        return new Acceso(filas::get, 1000, 500, 1000, false, "subconsulta");
    }

    // Su posición solo sirve para distinguirlas
    private static List<Ubicacion> ubicaciones(Derivada derivada) {

        List<Ubicacion> ubicaciones = new ArrayList<>();

        for (Row fila : derivada.filas().get()) {
            ubicaciones.add(new Ubicacion(ubicaciones.size() >>> 16, ubicaciones.size() & 0xffff, fila));
        }

        return ubicaciones;
    }

    private static Map<Object, List<Ubicacion>> agrupar(Collection<Ubicacion> filas, int columna) {

        Map<Object, List<Ubicacion>> grupos = new HashMap<>();

        for (Ubicacion ubicacion : filas) {
            grupos.computeIfAbsent(Tipos.llave(ubicacion.fila().getValores().get(columna)), v -> new ArrayList<>()).add(ubicacion);
        }

        return grupos;
    }

    private static <T> Supplier<T> unaVez(Supplier<T> origen) {
        return new Supplier<>() {

            private T valor;

            @Override
            public T get() {

                if (valor == null) {
                    valor = origen.get();
                }

                return valor;
            }
        };
    }

    private static String nombre(TableSchema schema, Object campo) {
        return campo instanceof Index.Campo c ? c.ruta().texto(nombre(schema, c.columna()))
                : schema.getColumnas().get((Integer) campo).getNombre();
    }

    private static List<String> nombres(TableSchema schema, List<?> columnas) {
        return columnas.stream().map(k -> nombre(schema, k)).toList();
    }

    // Separa las condiciones unidas por AND
    static List<Expression> separar(Expression condicion) {

        if (condicion == null) {
            return List.of();
        }

        if (condicion instanceof Expression.Binaria b && b.operador().equals("AND")) {
            List<Expression> partes = new ArrayList<>(separar(b.izquierda()));
            partes.addAll(separar(b.derecha()));
            return partes;
        }

        return List.of(condicion);
    }
}
