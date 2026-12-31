package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;

import java.util.List;

public class Insert implements Statement {

    private final String tableName;

    // Vacía si no se indicaron: todas, en el orden de la tabla
    private final List<String> columnas;

    // Uno de los dos es null. Una lista por fila
    private final List<List<Expression>> valores;
    private final Select select;

    public Insert(String tableName, List<String> columnas, List<List<Expression>> valores, Select select) {
        this.tableName = tableName;
        this.columnas = columnas;
        this.valores = valores;
        this.select = select;
    }

    public String getTableName() {
        return tableName;
    }

    public List<String> getColumnas() {
        return columnas;
    }

    public List<List<Expression>> getValores() {
        return valores;
    }

    public Select getSelect() {
        return select;
    }

    @Override
    public String toString() {
        return "INSERT INTO " + tableName + (select == null ? " VALUES " + valores : " " + select);
    }
}
