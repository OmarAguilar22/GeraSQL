package com.gerasql.parser.app;

import java.util.List;

// INSERT, UPDATE y DELETE
public interface Modificacion extends Statement {

    String getTableName();

    // Lo que pide RETURNING: null si no lleva, vacía si es *
    List<Select.Columna> getDevolver();
}
