package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;

import java.util.List;
import java.util.Map;

public class Insert implements Modificacion {

    private final String tableName;

    // Vacía si no se indicaron: todas, en el orden de la tabla
    private final List<String> columnas;

    // Uno de los dos es null. Una lista por fila
    private final List<List<Expression>> valores;
    private final Select select;

    // DEFAULT en lugar de un valor. Se reconoce porque es este objeto
    public static final Expression POR_DEFECTO = new Expression.Nombre(null, "DEFAULT");

    private final List<Select.Columna> devolver;

    // null si no hay ON CONFLICT
    private final Conflicto conflicto;

    // columnas vacía es cualquier clave única. asignaciones es null con DO NOTHING
    public record Conflicto(List<String> columnas, Map<String, Expression> asignaciones, Expression where) {
    }

    public Insert(
            String tableName, List<String> columnas, List<List<Expression>> valores, Select select,
            Conflicto conflicto, List<Select.Columna> devolver
    ) {
        this.tableName = tableName;
        this.columnas = columnas;
        this.valores = valores;
        this.select = select;
        this.devolver = devolver;
        this.conflicto = conflicto;
    }

    @Override
    public String getTableName() {
        return tableName;
    }

    public List<String> getColumnas() {
        return columnas;
    }

    public List<List<Expression>> getValores() {
        return valores;
    }

    public Conflicto getConflicto() {
        return conflicto;
    }

    public Select getSelect() {
        return select;
    }

    @Override
    public List<Select.Columna> getDevolver() {
        return devolver;
    }

    @Override
    public String toString() {
        return "INSERT INTO " + tableName + (select == null ? " VALUES " + valores : " " + select);
    }
}
