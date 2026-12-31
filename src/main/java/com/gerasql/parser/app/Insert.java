package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;

import java.util.List;

public class Insert implements Statement {

    private final String tableName;

    // Vacía si no se indicaron: todas, en el orden de la tabla
    private final List<String> columnas;
    private final List<Expression> valores;

    public Insert(String tableName, List<String> columnas, List<Expression> valores) {
        this.tableName = tableName;
        this.columnas = columnas;
        this.valores = valores;
    }

    public String getTableName() {
        return tableName;
    }

    public List<String> getColumnas() {
        return columnas;
    }

    public List<Expression> getValores() {
        return valores;
    }

    @Override
    public String toString() {
        return "INSERT INTO " + tableName + " VALUES " + valores;
    }
}
