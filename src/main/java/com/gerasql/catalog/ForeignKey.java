package com.gerasql.catalog;

import java.util.List;

// tabla y referencias son la tabla y las columnas a las que apunta
public record ForeignKey(List<Integer> columnas, String tabla, List<Integer> referencias, boolean cascada) {
}
