package com.gerasql.interprete;

import com.gerasql.parser.app.Select;
import com.gerasql.parser.dto.Column;
import com.gerasql.parser.dto.Expression;
import com.gerasql.storage.Row;
import com.gerasql.storage.StorageEngine;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

// Nombres visibles en un punto del programa. Cada subconsulta tiene el suyo y ve los de fuera
class Ambito {

    // Una tabla del FROM, o NEW y OLD en un trigger. fila cambia mientras se recorre
    static class Fuente {

        final String alias;
        final List<Column> columnas;
        List<Object> fila;

        // Dónde está guardada; solo mientras se recorre una tabla
        StorageEngine.Ubicacion ubicacion;

        Fuente(String alias, List<Column> columnas) {
            this.alias = alias;
            this.columnas = columnas;
        }

        // A VENTAS.CLIENTES también se la puede llamar CLIENTES
        boolean seLlama(String nombre) {
            return nombre.equalsIgnoreCase(alias) || nombre.equalsIgnoreCase(alias.substring(alias.indexOf('.') + 1));
        }
    }

    static class Variable {

        final Column columna;
        Object valor;

        Variable(Column columna, Object valor) {
            this.columna = columna;
            this.valor = valor;
        }
    }

    // abierto es null si aún no se abrió o ya se cerró
    static class Cursor {

        final Select select;
        Iterator<Row> abierto;

        Cursor(Select select) {
            this.select = select;
        }
    }

    // Dónde está el valor de un nombre: en una variable, o en la posición indice de una fuente
    record Referencia(Column columna, Variable variable, Fuente fuente, int indice) {

        Object leer() {
            return variable != null ? variable.valor : fuente.fila.get(indice);
        }
    }

    // La variable FOUND: la cambian OPEN y FETCH, nadie más
    static final Column ENCONTRADO = new Column("FOUND", "BOOL");

    final Ambito padre;

    // Parámetros, variables, NEW y OLD: sus valores no cambian durante una consulta
    private final boolean programa;

    final List<Fuente> fuentes = new ArrayList<>();
    private final Map<String, Variable> variables = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    private final Map<String, Cursor> cursores = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    // Fuentes usadas desde que se asignó; null si no interesa
    Set<Fuente> usadas;

    // Al agrupar, las únicas columnas que se pueden usar fuera de COUNT, SUM...; null si no hay grupos
    Set<Referencia> agrupadas;

    // Usa columnas de una consulta exterior: su resultado depende de la fila de fuera
    boolean correlacionado;

    // Ámbito de una consulta; padre es null si no hay nada fuera
    Ambito(Ambito padre) {
        this(padre, false);
    }

    private Ambito(Ambito padre, boolean programa) {
        this.padre = padre;
        this.programa = programa;
    }

    static Ambito dePrograma() {
        return new Ambito(null, true);
    }

    void agregar(Fuente fuente) {

        for (Fuente otra : fuentes) {
            if (otra.alias.equalsIgnoreCase(fuente.alias)) {
                throw new IllegalArgumentException("Tabla repetida: " + fuente.alias + ". Usa un alias");
            }
        }

        fuentes.add(fuente);
    }

    void declarar(Column columna, Object valor) {
        if (variables.putIfAbsent(columna.getNombre(), new Variable(columna, valor)) != null) {
            throw new IllegalArgumentException("Variable repetida: " + columna.getNombre());
        }
    }

    void quitar(String nombre) {
        variables.remove(nombre);
        cursores.remove(nombre);
    }

    // Variable que mantienen OPEN y FETCH
    void indicarEncontrado(boolean encontrado) {
        variables.put("FOUND", new Variable(ENCONTRADO, encontrado));
    }

    void declararCursor(String nombre, Select select) {
        if (cursores.putIfAbsent(nombre, new Cursor(select)) != null) {
            throw new IllegalArgumentException("Cursor repetido: " + nombre);
        }
    }

    Cursor cursor(String nombre) {

        Cursor cursor = cursores.get(nombre);

        if (cursor == null) {
            throw new IllegalArgumentException("No existe el cursor " + nombre);
        }

        return cursor;
    }

    // Si una columna y una variable se llaman igual, gana la columna
    Referencia resolver(Expression.Nombre nombre) {

        for (Ambito ambito = this; ambito != null; ambito = ambito.padre) {

            Referencia referencia = ambito.buscar(nombre);

            if (referencia == null) {
                continue;
            }

            if (ambito.usadas != null && referencia.fuente() != null) {
                ambito.usadas.add(referencia.fuente());
            }

            if (ambito.agrupadas != null && !ambito.agrupadas.contains(referencia)) {
                throw new IllegalArgumentException(
                        "La columna '" + nombre.nombre() + "' debe estar en GROUP BY o dentro de COUNT, SUM, AVG, MIN o MAX"
                );
            }

            if (!ambito.programa) {
                for (Ambito interior = this; interior != ambito; interior = interior.padre) {
                    interior.correlacionado = true;
                }
            }

            return referencia;
        }

        throw new IllegalArgumentException("No existe la columna o variable '"
                + (nombre.calificador() == null ? "" : nombre.calificador() + ".") + nombre.nombre() + "'");
    }

    private Referencia buscar(Expression.Nombre nombre) {

        Referencia encontrada = null;

        for (Fuente fuente : fuentes) {

            // NEW, OLD y las filas de un FOR siempre se indican: si no, taparían a las variables
            if (programa && nombre.calificador() == null) {
                break;
            }

            if (nombre.calificador() != null && !fuente.seLlama(nombre.calificador())) {
                continue;
            }

            for (int k = 0; k < fuente.columnas.size(); k++) {

                if (!fuente.columnas.get(k).getNombre().equalsIgnoreCase(nombre.nombre())) {
                    continue;
                }

                if (encontrada != null) {
                    throw new IllegalArgumentException(
                            "La columna '" + nombre.nombre() + "' es ambigua: indica la tabla"
                    );
                }

                encontrada = new Referencia(fuente.columnas.get(k), null, fuente, k);
            }
        }

        if (encontrada == null && nombre.calificador() == null && variables.containsKey(nombre.nombre())) {
            Variable variable = variables.get(nombre.nombre());
            encontrada = new Referencia(variable.columna, variable, null, -1);
        }

        return encontrada;
    }
}
