<p align="center"><a href="how-it-works.md">English</a> · <b>Español</b></p>

# Cómo funciona GeraSQL por dentro

Esta guía explica qué pasa desde que escribes una consulta hasta que los datos quedan en el disco. No hace falta saber cómo se hace una base de datos: basta con conocer algo de SQL y de programación.

Cada parte termina con el archivo de código donde está, para que puedas leerlo. Las rutas parten de `src/main/java/com/gerasql`.

## Contenido

1. [El recorrido completo](#1-el-recorrido-completo)
2. [De texto a instrucción](#2-de-texto-a-instrucción)
3. [Elegir cómo buscar](#3-elegir-cómo-buscar)
4. [Cómo se guardan las filas](#4-cómo-se-guardan-las-filas)
5. [Índices: el árbol B+](#5-índices-el-árbol-b)
6. [Transacciones y cortes de luz](#6-transacciones-y-cortes-de-luz)
7. [Leer y escribir a la vez](#7-leer-y-escribir-a-la-vez)
8. [Cifrado](#8-cifrado)
9. [El servidor](#9-el-servidor)
10. [Programas](#10-programas)
11. [Practica](#11-practica)
12. [En qué orden leer el código](#12-en-qué-orden-leer-el-código)
13. [Glosario](#13-glosario)

## 1. El recorrido completo

```mermaid
flowchart TD
    A["Texto SQL"] --> B["Lexer: separa en palabras"]
    B --> C["Parser: crea la instrucción"]
    C --> D["Executor: permisos y transacciones"]
    D --> E["Planificador: elige cómo buscar"]
    E --> F["Interprete: calcula el resultado"]
    F --> G["StorageEngine: filas e índices"]
    G --> H["Pager: páginas y caché"]
    H --> I["Cifrado"]
    I --> J[("Disco")]
```

Cada pieza solo habla con la siguiente. El intérprete no sabe que existe el cifrado, y el cifrado no sabe qué es una tabla. Así se puede cambiar una parte sin tocar las demás.

## 2. De texto a instrucción

Para el programa, `SELECT nombre FROM clientes WHERE id = 1` es solo una fila de letras. Entenderla lleva dos pasos.

**El lexer** la corta en piezas con tipo, llamadas *tokens*:

```
SELECT   IDENTIFIER(nombre)   FROM   IDENTIFIER(clientes)
WHERE    IDENTIFIER(id)       EQUALS NUMBER(1)
```

**El parser** comprueba que el orden tiene sentido y construye un árbol. La condición de `WHERE id = 1 AND total > 5 + 2` queda así:

```mermaid
flowchart TD
    Y["AND"] --> I["="]
    Y --> M[">"]
    I --> I1["id"]
    I --> I2["1"]
    M --> M1["total"]
    M --> S["+"]
    S --> S1["5"]
    S --> S2["2"]
```

Para calcularla se empieza por abajo: primero la suma, luego las comparaciones y al final el `AND`. La forma del árbol ya indica qué va antes, así que no hacen falta paréntesis.

El parser usa una función por cada nivel de prioridad: `OR` llama a `AND`, que llama a las comparaciones, que llaman a las sumas, y así hasta los valores. Esa técnica se llama *descenso recursivo*.

**Código:** `lexer/app/Lexer.java`, `parser/app/Parser.java` y `parser/dto/Expression.java`.

## 3. Elegir cómo buscar

Una misma consulta se puede resolver de varias maneras. Para encontrar un cliente entre 100 000 se puede:

- leer la tabla entera, o
- ir a un índice y leer unas pocas páginas.

El **planificador** calcula un coste aproximado para cada manera y elige la menor:

| Manera | Cuándo conviene |
|---|---|
| Leer toda la tabla | Es pequeña, o se necesitan casi todas las filas |
| Usar un índice | Se busca por igualdad o rango y salen pocas filas |
| Tabla hash en memoria | Se une con otra tabla por igualdad y hay que buscar muchas veces |

Con varias tablas también decide el orden: empieza por la que deja menos filas, para repetir menos trabajo. Con `LEFT`, `RIGHT` y `FULL JOIN` respeta el orden escrito, porque cambiarlo daría otro resultado.

No conoce el contenido exacto de las tablas. Supone que una igualdad deja una de cada 10 filas y un rango una de cada 3. A veces se equivoca: solo tarda más, el resultado es el mismo.

`EXPLAIN` muestra lo que eligió. Lo usarás en [la práctica](#11-practica).

**Código:** `interprete/Planificador.java` elige e `interprete/Interprete.java` ejecuta.

## 4. Cómo se guardan las filas

Leer un byte del disco cuesta casi lo mismo que leer unos miles. Por eso el archivo se divide en **páginas de 4096 bytes**, y siempre se lee o escribe una entera.

Dentro de una página, las filas crecen desde el final y sus posiciones desde el principio:

```
+-----------+-------+-------+----------------+--------+--------+
| cabecera  | pos 0 | pos 1 |  espacio libre | fila 1 | fila 0 |
+-----------+-------+-------+----------------+--------+--------+
              |       +------------------------^        ^
              +-----------------------------------------+
```

A cada fila se la encuentra con dos números: página y posición. Si la fila se mueve dentro de su página, su posición sigue siendo la misma y los índices no se enteran.

- **Una tabla** es una lista de páginas: cada una guarda el número de la siguiente.
- **Al borrar** una fila, su hueco se vuelve a usar.
- **Si un valor no cabe**, se guarda en otras páginas y en la fila queda dónde empieza.
- **El catálogo**, en la página 0, recuerda qué tablas, columnas, índices y permisos hay.
- **El `DEFAULT`** de una columna se guarda en el catálogo como texto SQL, y se calcula en cada `INSERT` que no la nombra.
- **Una secuencia** es una fila de la tabla `SYS_SECUENCIAS` con el próximo número. Si no avanza de uno en uno, `SYS_INCREMENTOS` dice cuánto. `SERIAL` es un `INT` cuyo `DEFAULT` pide ese número.

La **caché** conserva en memoria las páginas usadas hace poco. Cuando se llena, descarta la que lleva más tiempo sin usarse.

**Código:** `interprete/Secuencias.java`, `storage/Page.java`, `storage/RowSerializer.java`, `storage/StorageEngine.java` y `catalog/Catalog.java`.

## 5. Índices: el árbol B+

Un índice funciona como el de un libro: está ordenado y dice en qué página está cada cosa. GeraSQL usa un **árbol B+**, igual que MariaDB o PostgreSQL:

```mermaid
flowchart TD
    R["Raíz: 40 | 80"] --> A["Hoja: 5, 12, 31"]
    R --> B["Hoja: 40, 55, 72"]
    R --> C["Hoja: 80, 91, 99"]
```

Para buscar el 55 se mira la raíz: está entre 40 y 80, así que se baja por el centro. Con dos lecturas ya se encontró.

Cada nodo ocupa una página y caben cientos de claves cortas. Por eso el árbol es muy bajo: con cien claves por nodo, tres niveles llegan a un millón de filas.

- **Al insertar** en un nodo lleno, este se divide en dos y avisa al de arriba.
- **Los rangos** como `total > 100` son rápidos, porque las claves están en orden.
- **`UNIQUE` y `PRIMARY KEY`** son índices que, antes de insertar, miran si la clave ya está.

Un índice acelera las búsquedas, pero hay que actualizarlo en cada cambio. Crea solo los que uses.

**Código:** `storage/ArbolB.java`. `storage/Tipos.java` convierte cada valor en bytes que se ordenan igual que él.

## 6. Transacciones y cortes de luz

Pasar dinero de una cuenta a otra son dos cambios. Si se va la luz entre los dos, el dinero desaparece. Una **transacción** garantiza que se guardan los dos o ninguno.

Para lograrlo, el archivo principal no se toca al momento. Primero se anota en otro archivo, el **WAL** (`gerasql.db-wal`):

```mermaid
sequenceDiagram
    participant P as Programa
    participant M as Memoria
    participant W as WAL
    participant D as Archivo .db
    P->>M: UPDATE
    P->>W: COMMIT: añade las páginas cambiadas
    W-->>P: Guardado en el disco
    Note over W,D: Más tarde
    W->>D: Pasa las páginas al archivo
```

¿Qué pasa si hay un corte?

| Momento del corte | Al volver a abrir |
|---|---|
| Antes del `COMMIT` | El cambio no existe |
| Mientras se escribe el WAL | Está incompleto: una suma de comprobación lo detecta y se descarta |
| Después de guardar el WAL | Se lee el WAL y se recupera el cambio |
| Mientras se pasa al archivo | El WAL sigue entero: se vuelve a pasar |

Asegurar que algo está de verdad en el disco es lento. Si varios clientes terminan a la vez, se espera una sola vez para todos. Eso se llama *group commit*. Sus páginas también se cifran y se escriben juntas, una sola vez aunque varios cambiaran la misma.

Cuando el WAL pasa de 16 MB, sus páginas se llevan al archivo y vuelve a empezar vacío.

### Leer antes de escribir

`INSERT INTO t SELECT * FROM t` lee la misma tabla en la que escribe. Si insertara mientras lee, encontraría sus propias filas nuevas y no acabaría nunca. Por eso `INSERT` y `UPDATE` calculan primero todas las filas y después escriben la primera. Este error es famoso y se llama *problema de Halloween*.

**Código:** `storage/Wal.java`, `storage/Pager.java`, y los métodos `insertar` y `actualizar` de `interprete/Interprete.java`.

## 7. Leer y escribir a la vez

Si alguien suma todas las cuentas mientras otro mueve dinero entre ellas, el total podría salir mal. La solución fácil es hacer esperar a uno. GeraSQL hace otra cosa: conserva **varias versiones** de cada página.

```
Página 7:   versión 40        versión 41        versión 42
                |                                   |
     Ana empezó a leer aquí              la más reciente
```

Ana ve siempre la versión que había al empezar, aunque otros guarden cambios. Por eso leer nunca espera a escribir. Esta técnica se llama **MVCC** y también la usan PostgreSQL y MariaDB, aunque ellas guardan versiones de cada fila y GeraSQL de cada página.

Para escribir, cada transacción trabaja sobre **su propia copia** de las páginas que cambia, y nadie más la ve hasta el `COMMIT`. Además bloquea las filas que toca:

1. Ana cambia la fila 1 y Luis la 2. Son filas distintas: ninguno espera, aunque estén en la misma página.
2. Ana confirma. La copia de Luis se quedó vieja, así que GeraSQL la descarta y vuelve a hacer los cambios de Luis sobre la página nueva.
3. Si Luis quiere la fila 1 antes de que Ana confirme, espera.
4. Si Ana espera a Luis y Luis a Ana, ninguno terminaría nunca. Es un **abrazo mortal** (*deadlock*). GeraSQL lo nota porque las esperas forman un círculo, y revierte una de las dos.

Las instrucciones cambian las filas de una en una, pero una transacción abierta no estorba entre una instrucción y la siguiente. Un `UPDATE` que recorre la tabla busca antes sus filas en una foto, sin hacer esperar a nadie. Cuando le toca escribir, solo vuelve a mirar las páginas que cambiaron desde la foto. Una base de datos grande ejecuta varias a la vez, y ese es ahora el límite principal.

**Código:** `Pager.Instantanea` y `Pager.Escritura` en `storage/Pager.java`, `storage/Transaccion.java` y `Executor.java`.

## 8. Cifrado

Cada página se cifra con **AES-256-GCM** antes de ir al disco. Quien copie el archivo solo verá bytes sin sentido, y si cambia uno, se nota al leerlo.

La clave que cifra los datos no es tu contraseña:

```mermaid
flowchart LR
    P["Contraseña"] -->|"600 000 vueltas"| K["Clave de la ranura"]
    K -->|"abre"| M["Clave maestra al azar"]
    M -->|"cifra"| D["Páginas"]
```

- Cada administrador tiene una **ranura** con la clave maestra cifrada con su contraseña. Así varios pueden abrir la misma base sin compartir contraseña.
- Las 600 000 vueltas hacen lento comprobar una contraseña. Tú no lo notas, pero quien pruebe millones tardará muchísimo.

Falta un ataque: cambiar una página por una versión antigua de ella misma, que también está bien cifrada. Contra eso hay un **árbol de Merkle**, que resume todas las páginas en un solo valor:

```mermaid
flowchart TD
    S["Sello"] --> A["Resumen 1-2"]
    S --> B["Resumen 3-4"]
    A --> P1["Página 1"]
    A --> P2["Página 2"]
    B --> P3["Página 3"]
    B --> P4["Página 4"]
```

Si cambia cualquier página, cambia el sello. Y al modificar una solo hay que recalcular su camino hacia arriba, no todo el archivo.

Leer la base entera en cada arranque sería lento. Por eso, al cerrar bien, se guarda el resumen de cada página en `gerasql.db-huellas`. Al abrir basta con comprobar que esos resúmenes dan el sello, y cada página se compara con el suyo al leerla. Si el archivo falta, no coincide o el programa se cerró mal, se comprueba todo como antes. Por eso se puede borrar sin peligro.

El registro de consultas va cifrado en archivos aparte, con su propia clave guardada dentro de la base. No usa el WAL: así anotar una lectura no espera al disco.

**Código:** `storage/Registro.java`, `storage/Cifrado.java`, `storage/Credencial.java` y `storage/Merkle.java`. La función `ENCRYPT` está en `interprete/CurvaEliptica.java`.

## 9. El servidor

Un solo programa abre el archivo y los demás se conectan a él. Desde el mismo equipo se usa un *socket* local; desde otro, la red:

```mermaid
flowchart LR
    C1["Cliente local"] -->|"socket"| S["Servidor"]
    C2["Otro equipo"] -->|"TLS 1.3 + clave de red"| S
    S --> D[("gerasql.db")]
```

- **La huella** identifica al servidor, como en SSH. Si cambia, el cliente no se conecta.
- **La clave de red** es un secreto que copias una vez a cada equipo. Sin ella no se llega ni a probar contraseñas.
- **Límites:** admite 50 sesiones por red y otras 50 del mismo equipo (configurable con `GERASQL_CONEXIONES`), y cada IP puede abrir 50 conexiones sin iniciar sesión.
- **Réplicas:** una copia se conecta como un cliente más, compara las huellas de sus páginas y recibe solo las que cambiaron; después solo admite lecturas.
- **Protocolo de PostgreSQL:** en otro puerto opcional (`GERASQL_POSTGRES`), el servidor entiende el protocolo 3.0 para librerías que ya lo hablan.
- Los resultados grandes se envían por partes, para no llenar la memoria.

**Código:** `Servidor.java`, `Cliente.java`, `Canal.java`, `Tls.java`, `ClaveDeRed.java`, `Replica.java` y `Postgres.java`.

### El protocolo

Lo que necesita un conector. Los enteros son de 4 bytes, *big-endian*, y un **mensaje** es su longitud en bytes más el texto en UTF-8.

1. **TLS 1.3.** La huella es el SHA-256 del certificado, en hexadecimal. Se comprueba antes de enviar nada.
2. **Clave de red.** Cada lado envía 32 bytes al azar. La llave de cada sentido es `HMAC-SHA256(clave, sentido + azar del cliente + azar del servidor)`, donde `sentido` es `cliente` (lo que envía el cliente) o `servidor`. Desde ahí todo va en trozos de hasta 16384 bytes: longitud del trozo cifrado y AES-256-GCM con su etiqueta de 16 bytes al final. El *nonce* son 4 bytes a cero y el número de trozo, en 8 bytes, que empieza en 0 en cada sentido.
3. **Entrada.** Tres mensajes: `GeraSQL/1 json`, usuario y contraseña. Si la respuesta es un error sin texto, el usuario o la contraseña no son correctos.
4. **Instrucciones.** Un mensaje con cada una, y se espera su respuesta.

Una **respuesta** son cero o más partes (byte `0` y un mensaje) y un final: byte `1` si fue bien o `2` si falló, un byte que indica si hay una transacción abierta, y un mensaje con el error. Las partes se juntan y se leen por líneas, cada una en JSON:

- Un `SELECT`, un `SHOW` o un cambio con `RETURNING` empieza por las columnas, `[["id","INT"],["nombre","TEXT"]]`, y sigue con una lista por fila, `[1,"Ana"]`. `INT`, `BIGINT`, `FLOAT`, `BOOL`, `JSON` y `NULL` llegan como tales. Lo demás es texto, también `DECIMAL`, para no perder dígitos.
- Lo demás son cadenas con el mensaje del servidor, `"Registros actualizados: 3"`.

## 10. Programas

Las funciones, los procedimientos, los triggers y los bloques se analizan con el mismo parser. El intérprete recorre sus instrucciones una a una y guarda las variables en un *ámbito*, que es una tabla de nombre y valor.

- **Se guarda el texto**, en la tabla `SYS_OBJETOS`. Se vuelve a analizar al abrir la base.
- **Un bloque anónimo** no se guarda: se analiza, se ejecuta y se olvida.
- **Si falla a la mitad**, se deshace todo lo que hizo.
- **Los permisos** de un programa guardado son los que tienen en común quien lo llama y su dueño. Con `GRANT EXECUTE`, a quien lo llama le basta con los del dueño.

**Código:** `interprete/Rutinas.java`, `interprete/Ambito.java` e `interprete/Interprete.java`.

## 11. Practica

Abre la consola con una base nueva y prueba. Cada bloque termina con `/` en su propia línea.

**1. Llena una tabla con un bucle:**

```sql
CREATE SCHEMA practica;
CREATE TABLE practica.ventas (id INT PRIMARY KEY, cliente INT, total DECIMAL(10,2));
DO BEGIN
    FOR i IN 1..5000 DO
        INSERT INTO practica.ventas VALUES (i, i / 50, i * 1.5);
    END FOR;
END;
/
SELECT COUNT(*), SUM(total) FROM practica.ventas;
```

**2. Mira cómo cambia el plan al crear un índice:**

```sql
EXPLAIN SELECT * FROM practica.ventas WHERE cliente = 20;
CREATE INDEX por_cliente ON practica.ventas (cliente);
EXPLAIN SELECT * FROM practica.ventas WHERE cliente = 20;
```

Antes dice `toda la tabla` y después `índice por_cliente`. ¿Qué dirá si buscas `cliente + 0 = 20`? Pruébalo: el índice guarda `cliente`, no el resultado de una cuenta, y ya no sirve.

**3. Deshaz un error:**

```sql
BEGIN;
DELETE FROM practica.ventas;
SELECT COUNT(*) FROM practica.ventas;
ROLLBACK;
SELECT COUNT(*) FROM practica.ventas;
```

**4. Provoca un fallo a la mitad de un bloque:**

```
DO BEGIN
    DELETE FROM practica.ventas WHERE id <= 100;
    RAISE 'algo salió mal';
END;
/
```

Cuenta otra vez las filas: no falta ninguna.

**5. Comprueba el cifrado.** Cierra la consola y busca en `gerasql.db` algún texto que hayas guardado. No aparecerá.

**6. Simula un corte.** Inserta varias filas, cierra el programa a la fuerza desde el administrador de tareas y vuelve a abrirlo. Las filas confirmadas siguen ahí.

## 12. En qué orden leer el código

1. `lexer/app/Lexer.java`: corto y sin dependencias.
2. `parser/app/Parser.java`: empieza por `parseSelect` y sigue las llamadas.
3. `storage/Page.java`: cómo se organizan 4096 bytes.
4. `storage/StorageEngine.java`: insertar, buscar y borrar filas.
5. `storage/ArbolB.java`: el algoritmo más interesante.
6. `interprete/Planificador.java` e `interprete/Interprete.java`.
7. `storage/Wal.java` y `storage/Pager.java`: lo más difícil. Déjalo para el final.
8. `Replica.java` y `Postgres.java`: cómo se sincroniza una copia y cómo se atiende a los clientes de PostgreSQL.

Las pruebas de `src/test` también enseñan: muestran qué debe pasar en cada caso, y qué debe fallar.

**Ideas para tu primer cambio**, de menos a más difícil: una función `REPLACE`, una función `ROUND`, `EXCEPT` y `ALTER TABLE ... RENAME TO`.

## 13. Glosario

| Palabra | Significado |
|---|---|
| Página | Trozo de 4096 bytes. Es lo mínimo que se lee o escribe |
| Token | Cada pieza de una instrucción: una palabra, un número, un símbolo |
| Árbol B+ | Árbol ordenado y muy bajo que usan los índices |
| Plan | La manera elegida para resolver una consulta |
| Transacción | Grupo de cambios que se guardan todos o ninguno |
| WAL | Archivo donde se anotan los cambios antes de aplicarlos |
| MVCC | Guardar varias versiones para que leer no espere a escribir |
| Catálogo | Dónde la base recuerda qué tablas y permisos hay |
| Esquema | Grupo de tablas con un nombre: `ventas.clientes` |
| Réplica | Copia de solo lectura que sigue a otro servidor |
| Bloque anónimo | Programa que se ejecuta una vez y no se guarda |
