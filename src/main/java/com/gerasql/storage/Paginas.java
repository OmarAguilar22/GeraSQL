package com.gerasql.storage;

// De dónde salen las páginas: la transacción que escribe (Pager) o una foto de lo confirmado
public interface Paginas {

    // No se puede modificar lo que devuelve
    Page pagina(int pageId);

    default Page modificable(int pageId) {
        throw new IllegalStateException("Es de solo lectura");
    }

    default int nuevaPagina() {
        throw new IllegalStateException("Es de solo lectura");
    }

    default void catalogoCambiado() {
        throw new IllegalStateException("Es de solo lectura");
    }
}
