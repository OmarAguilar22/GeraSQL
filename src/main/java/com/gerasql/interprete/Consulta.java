package com.gerasql.interprete;

import com.gerasql.parser.dto.Column;
import com.gerasql.storage.Row;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

// Un SELECT listo para ejecutarse. recorrido entrega las filas de una en una mientras le respondan true.
// plan explica cómo las busca
record Consulta(List<Column> columnas, Consumer<Predicate<Row>> recorrido, List<String> plan) {

    List<Row> filas() {

        List<Row> filas = new ArrayList<>();

        recorrido.accept(filas::add);

        return filas;
    }
}
