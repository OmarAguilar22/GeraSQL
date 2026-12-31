package com.gerasql.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class Row {

    private final List<Object> valores;

    public Row(List<Object> valores) {
        // List.copyOf no admite null, y NULL es un valor válido
        this.valores = Collections.unmodifiableList(new ArrayList<>(valores));
    }

    public List<Object> getValores() {
        return valores;
    }

    @Override
    public String toString() {
        return valores.toString();
    }
}
