package com.gerasql.parser.app;

import com.gerasql.parser.dto.Privilege;
import com.gerasql.parser.dto.Routine;

import java.util.List;

// Objetos programables: se guardan como texto y se vuelven a analizar al abrir la base
public sealed interface CreateObject extends Statement {

    String nombre();

    String tipo();

    boolean reemplazar();

    record CreateRoutine(boolean reemplazar, Routine rutina) implements CreateObject {

        @Override
        public String nombre() {
            return rutina.nombre();
        }

        @Override
        public String tipo() {
            return rutina.esFuncion() ? "FUNCTION" : "PROCEDURE";
        }
    }

    record CreatePackage(boolean reemplazar, String nombre, List<Routine> rutinas) implements CreateObject {

        @Override
        public String tipo() {
            return "PACKAGE";
        }
    }

    record CreateTrigger(
            boolean reemplazar,
            String nombre,
            boolean antes,
            Privilege evento,
            String tableName,
            List<Statement> cuerpo
    ) implements CreateObject {

        @Override
        public String tipo() {
            return "TRIGGER";
        }
    }
}
