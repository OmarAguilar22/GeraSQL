<p align="center">
  <img src="logo/gerasql.png" alt="Logo de GeraSQL" width="280">
</p>

<p align="center"><a href="README.md">English</a> · <b>Español</b></p>

# GeraSQL

Motor de base de datos SQL escrito en Java 21, sin dependencias. Pensado para proyectos pequeños: funciona como un archivo local, dentro de tu programa Java o como servidor para varios equipos.

- **Cifrado siempre:** cada página del archivo va con AES-256-GCM.
- **Transacciones:** `BEGIN`, `COMMIT` y `ROLLBACK`, con recuperación tras un corte. Varias pueden escribir a la vez, y leer no espera a quien escribe.
- **SQL:** `JOIN`, `LEFT`, `RIGHT` y `FULL JOIN`, `WITH`, funciones de ventana, `ON CONFLICT`, `RETURNING`, subconsultas, índices, claves foráneas, funciones, procedimientos, paquetes, bloques anónimos, triggers, tareas programadas y esquemas.
- **Tipos:** `DECIMAL`, `JSON`, `UUID`, `BLOB`, fechas con zona horaria y texto en cualquier idioma.
- **Usuarios y permisos** por tabla y por tipo de objeto.
- **Servidor:** réplicas de solo lectura para repartir consultas y protocolo de PostgreSQL opcional.

La rama `master` es siempre la versión estable. Para descargarla:

```
git clone https://github.com/OmarAguilar22/GeraSQL.git
```

¿Quieres aprender cómo se hace una base de datos? Lee **[Cómo funciona GeraSQL por dentro](docs/como-funciona.md)**.

## Contenido

- [Instalación](#instalación)
- [Primeros pasos](#primeros-pasos)
- [Guía de SQL](#guía-de-sql)
- [Programas](#programas)
- [Usuarios y permisos](#usuarios-y-permisos)
- [Cifrado](#cifrado)
- [Registro de consultas](#registro-de-consultas)
- [Copias de seguridad](#copias-de-seguridad)
- [Conectarse desde otro equipo](#conectarse-desde-otro-equipo)
- [Copias en otros servidores](#copias-en-otros-servidores)
- [Programas hechos para PostgreSQL](#programas-hechos-para-postgresql)
- [Usarlo desde Java](#usarlo-desde-java)
- [Usarlo desde otros lenguajes](#usarlo-desde-otros-lenguajes)
- [Límites](#límites)
- [Desarrollo](#desarrollo)

## Instalación

Primero se compila. Hace falta un JDK 21 y Maven:

```
mvn package
```

Esto crea `target/gerasql-1.0-SNAPSHOT.jar`.

### Windows

```
powershell -ExecutionPolicy Bypass -File servidor\instalar.ps1
```

Crea `GeraSQL.exe` y su acceso en el menú Inicio. No necesita permisos de administrador. La base queda en `C:\ProgramData\GeraSQL\datos`, una carpeta que solo pueden abrir tu usuario y los administradores. Para actualizar, ejecútalo otra vez: no toca los datos.

### Linux, como servicio

Necesita systemd y Java 21. Copia al servidor el jar, `servidor/instalar.sh` y `servidor/gerasql.png`, los tres en la misma carpeta:

```
sudo bash instalar.sh gerasql-1.0-SNAPSHOT.jar
sudo bash instalar.sh gerasql-1.0-SNAPSHOT.jar 192.168.0.10:5454
```

La primera forma solo acepta conexiones del mismo equipo; la segunda, también por red en esa IP y puerto. La primera vez pide el usuario y la contraseña del administrador.

Para entrar desde ese equipo:

```
sudo usermod -aG gerasql TU_USUARIO
gerasql
```

Después de `usermod` hay que cerrar la sesión y volver a entrar.

### Con Docker, para desarrollo

No hace falta Java ni Maven. Crea un archivo `.env` en la carpeta del proyecto con la contraseña del administrador, de al menos 12 caracteres:

```
GERASQL_PASSWORD='tu contraseña'
```

Y arranca el servidor:

```
docker compose up -d
docker compose logs gerasql
docker compose exec gerasql cat /var/lib/gerasql/llave/llave.red
```

La segunda orden muestra la huella y la tercera, la clave de red: es lo que piden los conectores, junto con el usuario `admin` y su contraseña. El servidor queda en `127.0.0.1:5454`, solo para este equipo.

Para abrir la consola:

```
docker compose exec gerasql gerasql
```

- `GERASQL_USUARIO` y `GERASQL_PUERTO`, también en `.env`, cambian el usuario y el puerto. El usuario y la contraseña solo se usan la primera vez, al crear la base.
- **Archivos de inicio:** los `.sql` de una carpeta montada en `/inicio.d` se ejecutan, por orden de nombre, al crear la base. Si uno falla, el contenedor no arranca: corrígelo y bórrala con `docker compose down -v`.
- **Para otros contenedores,** el servidor escribe `HUELLA` y `CLAVE_DE_RED` en `/conexion/red.env`. Monta un volumen en `/conexion` y compártelo con ellos, solo para leer. Quien lo lea aún necesita un usuario y su contraseña.
- `docker compose up -d --build` actualiza el servidor después de cambiar el código.
- `docker compose down` conserva los datos. **`docker compose down -v` los borra**, junto con la llave.
- Es para desarrollo: los datos y la llave quedan en el mismo volumen, y la contraseña, en `.env`.

### La consola

El comando `gerasql` es el cliente, como `psql` en PostgreSQL. Lo crea el instalador de Linux; `gerasql-cliente`, su nombre anterior, sigue funcionando.

```
gerasql                                              # el servidor de este equipo
gerasql -h 192.168.0.10 -p 5454 -U ana               # otro servidor
gerasql -U ana -c "SELECT * FROM pedidos"            # ejecuta una consulta y termina
```

| Opción | Qué indica | Si falta |
|---|---|---|
| `-h` | IP o nombre del servidor | `127.0.0.1` si pones `-p`; si no, el socket de este equipo |
| `-p` | Puerto | `5454` |
| `-U` | Usuario | Lo pregunta |
| `-c` | Una instrucción, también `EXPORT DATABASE` | Abre la consola |

Sin instalar, las mismas opciones van detrás de `java -jar gerasql-1.0-SNAPSHOT.jar`.

**Un archivo `.sql`** se ejecuta con `gerasql -U ana < archivo.sql`. Cada instrucción va en una línea, y un programa termina con una línea `/`. Si alguna falla, sigue con las demás y sale con código 1.

**En un script**, guarda la contraseña en la variable `GERASQL_CLIENTE_PASSWORD` e indica `-U`. El resultado va a la salida normal y los errores a la de errores, con código de salida 1:

```
gerasql -U ana -c "SELECT * FROM pedidos" > pedidos.txt
```

- La contraseña no se puede escribir como opción: la verían los demás usuarios del equipo. Lo mismo pasa con el texto de `-c`, así que no pongas ahí datos secretos.
- La primera vez que te conectes por red a un servidor, hazlo sin `-c`, para comprobar su huella y guardar la clave de red.

### Dónde se guarda todo

Las rutas siguen el esquema habitual de MariaDB y MySQL:

| Qué | Linux | Windows |
|---|---|---|
| Datos | `/var/lib/gerasql/datos` | `C:\ProgramData\GeraSQL\datos` |
| Llave, certificado y clave de red | `/var/lib/gerasql/llave` | *(solo en modo servidor)* |
| Programa | `/opt/gerasql` | `%LOCALAPPDATA%\Programs\GeraSQL` |
| Socket local | `/run/gerasql/socket` | |
| Registro | `journalctl -u gerasql` | |

En Linux, los datos y la llave solo los puede leer el usuario `gerasql`, que no puede iniciar sesión, y root. No guardes las copias de la base junto a las de la llave: quien tenga las dos puede leer los datos.

### Sin instalar

```
java -jar target/gerasql-1.0-SNAPSHOT.jar
```

Abre o crea `gerasql.db` en la carpeta actual.

| Opción | Qué hace |
|---|---|
| *(ninguna)* | Abre `gerasql.db` en la carpeta actual |
| `--conectar SOCKET` o `--conectar IP:PUERTO` | Se conecta a un servidor. Admite las [opciones de la consola](#la-consola) |
| `--preparar BASE LLAVE` | Prepara una base para el servidor |
| `--servidor BASE LLAVE SOCKET [IP:PUERTO]` | Arranca el servidor |
| `--jobs` | Ejecuta las tareas pendientes y termina |

## Primeros pasos

La primera vez se crea el administrador. La contraseña debe tener al menos 12 caracteres. **Si se pierden todas las contraseñas de administrador, los datos no se pueden recuperar.**

En la consola:

- Cada instrucción va en una línea.
- Las funciones, procedimientos, paquetes, triggers y bloques pueden ocupar varias. Se terminan con `/` en una línea aparte.
- `.exit` sale.

```sql
CREATE TABLE clientes (id INT PRIMARY KEY, nombre TEXT NOT NULL, alta DATE);
INSERT INTO clientes VALUES (1, 'José Muñoz', '2024-05-10');
INSERT INTO clientes VALUES (2, 'Ana O''Hara', CURRENT_DATE);
SELECT nombre, alta FROM clientes WHERE id = 1;
```

Una comilla dentro de un texto se escribe doble.

## Guía de SQL

### Tipos

| Tipo | También | Contenido |
|---|---|---|
| `INT` | `INTEGER` | Entero de 32 bits |
| `BIGINT` | `INT8` | Entero de 64 bits: hasta 9 223 372 036 854 775 807 |
| `DECIMAL(p,s)` | `NUMERIC` | Exacto, hasta 38 dígitos. Para dinero |
| `FLOAT` | `DOUBLE`, `REAL` | Aproximado, 64 bits |
| `TEXT` | `VARCHAR` | Texto Unicode |
| `VARCHAR(n)` | | Texto de hasta `n` caracteres. Si es más largo, da error |
| `BOOLEAN` | `BOOL` | `TRUE` o `FALSE` |
| `DATE` | | `'2024-05-10'` |
| `TIMESTAMP` | | Fecha y hora sin zona. `CURRENT_TIMESTAMP` se guarda con la hora de la sesión |
| `TIMESTAMPTZ` | `TIMESTAMP WITH TIME ZONE` | Momento exacto, se muestra en la zona de la sesión |
| `SERIAL`, `BIGSERIAL` | | `INT` o `BIGINT` que [aumenta solo](#identificadores-automáticos-y-valores-por-defecto) |
| `UUID` | | `GEN_RANDOM_UUID()` crea uno |
| `JSON` | `JSONB` | Se comprueba al guardarlo |
| `BLOB` | `BYTEA` | Bytes: `X'00ff'` |

Un valor puede ocupar hasta 16 MB. `CAST(valor AS TIPO)` convierte entre tipos. Un texto como `'89.50'` se puede guardar en un `DECIMAL` sin `CAST`: así lo entregan los conectores.

### Tablas, claves e índices

```sql
CREATE TABLE pedidos (id INT PRIMARY KEY, cliente INT REFERENCES clientes(id) ON DELETE CASCADE, total DECIMAL(10,2), datos JSON);
CREATE INDEX por_total ON pedidos (total);
CREATE UNIQUE INDEX por_nombre ON clientes (nombre);
INSERT INTO pedidos VALUES (10, 1, 199.90, '{"envio": "urgente", "articulos": ["libro", "taza"]}');
INSERT INTO pedidos (id, total) VALUES (11, 45);
UPDATE pedidos SET total = total * 1.16 WHERE id = 11;
DELETE FROM pedidos WHERE total < 1;
```

A una tabla que ya existe se le añaden claves con `ALTER TABLE t ADD PRIMARY KEY (columna)` y `ALTER TABLE t ADD FOREIGN KEY (columna) REFERENCES otra (columna)`.

`CHECK` rechaza las filas que no cumplen una condición:

```sql
CREATE TABLE articulos (nombre TEXT, precio DECIMAL(10,2) CHECK (precio >= 0), hay INT);
ALTER TABLE articulos ADD CONSTRAINT tope CHECK (hay BETWEEN 0 AND 100);
ALTER TABLE articulos DROP CONSTRAINT tope;
```

- Admite columnas de la misma tabla, valores y funciones del sistema. Si el resultado es `NULL`, la fila se acepta.
- Sin nombre se llama `CHECK_1`, `CHECK_2`... `SHOW CHECKS` los muestra.
- Para cambiar el nombre de una columna que usa un `CHECK`, o borrarla, quita antes el `CHECK`.

También se le añaden y quitan columnas:

```sql
ALTER TABLE clientes ADD COLUMN puntos BIGINT NOT NULL DEFAULT 0;
ALTER TABLE clientes ADD COLUMN IF NOT EXISTS nota TEXT;
ALTER TABLE clientes DROP COLUMN nota;
```

- La columna nueva va al final y admite lo mismo que en `CREATE TABLE`: `DEFAULT`, `NOT NULL`, `UNIQUE`, `REFERENCES`, `SERIAL`...
- Sin `DEFAULT` es inmediato, aunque la tabla sea enorme: las filas que ya estaban quedan con `NULL`. Con `DEFAULT` se reescriben todas.
- `NOT NULL` sin `DEFAULT` falla si la tabla ya tiene filas.
- `DROP COLUMN` reescribe la tabla y quita también los índices y claves foráneas de esa columna. Falla si otra tabla apunta a ella. No revisa vistas, funciones ni triggers: los que la usen fallarán al ejecutarse.
- Una clave foránea puede unir `INT` con `BIGINT`.

Y se cambian las que ya existen:

```sql
ALTER TABLE clientes ALTER COLUMN id TYPE BIGINT;
ALTER TABLE clientes ALTER COLUMN puntos SET DEFAULT 10;
ALTER TABLE clientes ALTER COLUMN puntos DROP DEFAULT;
ALTER TABLE clientes RENAME COLUMN puntos TO saldo;
```

- `TYPE` convierte cada valor como lo haría `CAST`. Si alguno no se puede convertir o no cabe, la tabla queda como estaba.
- Al pasar un `SERIAL` a `BIGINT`, se convierte en `BIGSERIAL`. Las columnas que apuntan a él pueden seguir siendo `INT`, pero cámbialas también si vas a pasar de 2 147 483 647.
- `RENAME` no cambia vistas, funciones ni triggers. Al renombrar una columna `SERIAL`, su secuencia también cambia de nombre.
- `DROP DEFAULT` en una columna `SERIAL` borra su secuencia: pasa a ser un entero normal.

### Identificadores automáticos y valores por defecto

```sql
CREATE TABLE productos (id SERIAL PRIMARY KEY, nombre TEXT NOT NULL, activo BOOLEAN DEFAULT TRUE);
INSERT INTO productos (nombre) VALUES ('Lápiz');
INSERT INTO productos (nombre) VALUES ('Goma'), ('Regla');
CREATE TABLE sesiones (id UUID PRIMARY KEY DEFAULT GEN_RANDOM_UUID(), producto INT REFERENCES productos(id), creada TIMESTAMPTZ DEFAULT NOW());
INSERT INTO sesiones (producto) VALUES (1);
SELECT * FROM sesiones;
CREATE SEQUENCE folio START WITH 1000;
CREATE SEQUENCE bloques INCREMENT BY 50;
SELECT NEXTVAL('folio');
ALTER SEQUENCE folio RESTART WITH 5000;
ALTER TABLE productos ALTER COLUMN activo SET NOT NULL;
```

**Indica siempre las columnas al insertar.** Las que no nombres toman su valor por defecto. Con varias filas en un mismo `VALUES`, se guardan todas o ninguna.

| Opción | Qué hace |
|---|---|
| `SERIAL`, `BIGSERIAL` | Entero que aumenta solo: 1, 2, 3... Incluye `NOT NULL`, pero no `PRIMARY KEY` |
| `DEFAULT valor` | Valor si no se indica la columna. Admite valores, cuentas y funciones del sistema |
| `NOT NULL` | No admite `NULL`. Se pone o quita después con `ALTER COLUMN c SET NOT NULL` o `DROP NOT NULL` |
| `CREATE SEQUENCE` | Contador independiente. `NEXTVAL('nombre')` da el siguiente número. Avanza de uno en uno, o lo que diga `INCREMENT BY` |

- Una columna `SERIAL` usa la secuencia `TABLA_COLUMNA_SEQ`, que se borra con la tabla o la columna. Si insertas tú los números, ajústala después con `ALTER SEQUENCE ... RESTART WITH`.
- Puede haber huecos: un número pedido en una transacción no se devuelve al hacer `ROLLBACK`, como en PostgreSQL.
- Para conocer el número antes de insertar, pídelo con `SELECT NEXTVAL('productos_id_seq')` e insértalo tú.
- Solo el dueño de una secuencia o un administrador puede usar `NEXTVAL`. Para insertar en la tabla no hace falta ese permiso.
- `SERIAL` se pone al crear la tabla o añadir la columna, no a una que ya existe. `DEFAULT` se puede [cambiar después](#tablas-claves-e-índices).
- Las secuencias son de 64 bits, y `NEXTVAL` devuelve un `BIGINT`. Una columna `SERIAL` se agota en 2 147 483 647: si esperas más filas, usa `BIGSERIAL`.

### Insertar y actualizar con una consulta

```sql
CREATE TABLE archivo (id INT PRIMARY KEY, nombre VARCHAR(50));
INSERT INTO archivo (id, nombre) SELECT id, nombre FROM productos WHERE activo = TRUE;
UPDATE archivo SET nombre = (SELECT UPPER(p.nombre) FROM productos p WHERE p.id = archivo.id) WHERE id IN (SELECT id FROM productos);
```

- **`INSERT`** añade todas las filas del `SELECT` o ninguna.
- **`UPDATE`** admite un `SELECT` entre paréntesis en `SET` y en `WHERE`. En `SET` debe dar una sola columna y como máximo una fila. Si no encuentra ninguna, guarda `NULL`: el `WHERE` del ejemplo evita que ocurra.
- Hace falta permiso de `SELECT` en las tablas que se leen.

### Recuperar las filas que cambian

```sql
INSERT INTO clientes (nombre) VALUES ('Ana'), ('Luis') RETURNING id;
UPDATE productos SET precio = precio * 2 WHERE id = 1 RETURNING id, precio;
DELETE FROM pedidos WHERE id = 10 RETURNING *;
```

- En `INSERT` y `UPDATE`, `RETURNING` devuelve cada fila como quedó guardada, con su `id` y lo que cambiaran los triggers. En `DELETE`, la fila que había. `RETURNING *` da todas las columnas.
- Hace falta permiso de `SELECT` en la tabla.
- No se puede usar dentro de un programa.

### Eliminar tablas

- `DROP TABLE IF EXISTS nombre` no falla si la tabla no existe. También vale con `DROP SEQUENCE`.
- `DROP TABLE nombre CASCADE` quita además las claves foráneas de otras tablas que apuntan a ella. Las filas de esas tablas se quedan. Hay que ser dueño de todas.

### Ver las tablas

`SHOW COLUMNS` muestra las columnas de todas las tablas que puedes leer: tipo, si admiten `NULL`, valor por defecto y posición en la clave primaria. `SHOW INDEXES` y `SHOW FOREIGN KEYS` muestran los índices y las claves foráneas de esas tablas; `SHOW CHECKS`, sus condiciones, y `SHOW SEQUENCES`, las secuencias que puedes usar.

### Esquemas

```sql
CREATE SCHEMA ventas;
CREATE TABLE ventas.facturas (id INT PRIMARY KEY, cliente INT REFERENCES clientes(id), total DECIMAL(10,2));
INSERT INTO ventas.facturas VALUES (1, 1, 250);
SELECT c.nombre, facturas.total FROM ventas.facturas JOIN clientes c ON c.id = facturas.cliente;
```

Un esquema agrupa tablas. Dentro de una consulta, `ventas.facturas` también se puede llamar `facturas`. Las tablas sin esquema están en `public`.

`CREATE SCHEMA ventas AUTHORIZATION ana` se lo da a un usuario, que puede crear tablas en él. Solo un administrador crea o borra esquemas, y para borrarlo debe estar vacío. Las funciones y los procedimientos se agrupan en [paquetes](#paquetes).

### Consultas

```sql
SELECT c.nombre, COUNT(p.id) AS pedidos, SUM(p.total) AS total FROM clientes c LEFT JOIN pedidos p ON p.cliente = c.id GROUP BY c.nombre HAVING COUNT(*) > 0 ORDER BY c.nombre LIMIT 10 OFFSET 0;
SELECT c.nombre, p.id FROM clientes c FULL JOIN pedidos p ON p.cliente = c.id;
SELECT nombre FROM clientes WHERE id IN (SELECT cliente FROM pedidos WHERE total > 100);
SELECT nombre FROM clientes c WHERE NOT EXISTS (SELECT id FROM pedidos p WHERE p.cliente = c.id);
SELECT nombre FROM clientes WHERE nombre LIKE 'Jos%' ORDER BY nombre COLLATE 'es';
SELECT nombre, CASE WHEN precio >= 1000 THEN 'caro' ELSE 'barato' END AS gama FROM productos WHERE precio BETWEEN 10 AND 5000;
SELECT DISTINCT cliente FROM pedidos ORDER BY cliente;
SELECT COUNT(DISTINCT cliente) FROM pedidos;
SELECT nombre FROM clientes UNION SELECT nombre FROM productos ORDER BY nombre LIMIT 10;
EXPLAIN SELECT * FROM pedidos WHERE id = 10;
```

- `JOIN`, `LEFT JOIN`, `RIGHT JOIN`, `FULL JOIN` y `CROSS JOIN`. `FROM a, b` es lo mismo que `a CROSS JOIN b`: junta cada fila con todas.
- En `LIKE`, `%` es cualquier texto y `_` un carácter. `\` delante les quita ese significado, u otro carácter si lo indicas: `LIKE '50!%' ESCAPE '!'`. Distingue mayúsculas y acentos.
- `BETWEEN` incluye los dos extremos.
- **`CASE`** también admite `CASE columna WHEN valor THEN ...`. Sin `ELSE`, lo que no coincide da `NULL`. Todas las ramas deben dar el mismo tipo, o números.
- **`DISTINCT`** quita las filas repetidas. Con él, `ORDER BY` solo puede usar lo que está en el `SELECT`. También vale en `COUNT`, `SUM` y `AVG`.
- **`UNION`** junta varios `SELECT` y quita las repetidas; `UNION ALL` las deja. Deben tener las mismas columnas, con tipos compatibles. Los nombres salen del primero, y `ORDER BY` y `LIMIT` valen para el conjunto. Para que valgan para uno solo, ponlo entre paréntesis: `(SELECT ... LIMIT 5) UNION (SELECT ... LIMIT 5)`.
- `COLLATE 'es'` ordena con las reglas de un idioma.
- `EXPLAIN` muestra cómo se buscarán las filas y qué índices se usan.
- Entre enteros la división es entera: `7 / 2` da 3 y `7 / 2.0` da 3.5.

### Consultas avanzadas

```sql
WITH RECURSIVE equipo AS (
    SELECT id, nombre, 0 AS nivel FROM empleados WHERE jefe IS NULL
    UNION ALL
    SELECT e.id, e.nombre, q.nivel + 1 FROM empleados e JOIN equipo q ON e.jefe = q.id
)
SELECT * FROM equipo ORDER BY nivel;

SELECT c.nombre, u.total
FROM clientes c
CROSS JOIN LATERAL (SELECT total FROM pedidos WHERE cliente = c.id ORDER BY id DESC LIMIT 3) AS u;

SELECT nombre, ROW_NUMBER() OVER (PARTITION BY ciudad ORDER BY total DESC) AS puesto FROM ventas;

INSERT INTO visitas (pagina, n) VALUES ('inicio', 1)
ON CONFLICT (pagina) DO UPDATE SET n = visitas.n + EXCLUDED.n;

SELECT TO_CHAR(DATE_TRUNC('month', fecha), 'YYYY-MM') AS mes, STRING_AGG(nombre, ', ' ORDER BY nombre)
FROM ventas GROUP BY DATE_TRUNC('month', fecha);
```

- **Subconsultas en `FROM`:** necesitan un nombre. Con `LATERAL` ven las tablas que van antes.
- **`WITH`:** cada consulta se calcula una vez aunque se use varias, y ve a las anteriores. Con `RECURSIVE` se usa a sí misma, hasta 1 000 000 de filas. Con `UNION` en lugar de `UNION ALL`, un ciclo termina.
- **`OVER`:** admite `ROW_NUMBER`, `RANK`, `DENSE_RANK`, `LAG`, `LEAD`, `FIRST_VALUE`, `LAST_VALUE` y los agregados, pero no `ROWS BETWEEN`. Para filtrar por su resultado, ponlo en una subconsulta.
- **`ON CONFLICT`:** con `DO NOTHING` no hace falta indicar columnas. `DO UPDATE` necesita permiso de `SELECT` y `UPDATE`.
- **`ILIKE`** es `LIKE` sin distinguir mayúsculas. No usa índices.
- **`valor::TIPO`** es `CAST(valor AS TIPO)`.
- **`TO_CHAR`** usa los patrones de PostgreSQL para fechas y números. Los meses y los días van en inglés.
- **Repartir trabajo entre programas:** `SELECT ... LIMIT 1 FOR UPDATE SKIP LOCKED` toma la primera fila que nadie tiene bloqueada. Con `NOWAIT` falla en vez de esperar.
- **Candados con número:** `pg_advisory_lock(7)`, `pg_try_advisory_lock(7)` y `pg_advisory_unlock(7)`, y los de `xact`, que se sueltan al terminar la transacción.

### Fechas y zonas horarias

```sql
SET TIME ZONE 'America/Mexico_City';
SELECT NOW(), CURRENT_DATE, CURRENT_DATE + 30;
SELECT DATE '2024-12-31' - DATE '2024-01-01';
SELECT NOW() AT TIME ZONE 'Asia/Tokyo';
```

La zona se elige en cada sesión. Si no, se usa la del equipo donde está la base.

### JSON

```sql
SELECT datos ->> 'envio', datos -> 'articulos' ->> 0 FROM pedidos WHERE id = 10;
```

`->` devuelve JSON y `->>` texto. La posición en una lista empieza en 0.

Para buscar rápido por un campo, crea un índice sobre él:

```sql
CREATE INDEX por_email ON pedidos (datos ->> 'email');
CREATE INDEX por_edad ON pedidos (CAST(datos ->> 'edad' AS INT));
SELECT id FROM pedidos WHERE datos ->> 'email' = 'ana@example.com';
```

La consulta debe usar la misma expresión que el índice, con el mismo `CAST` si lo lleva. También puede ser `UNIQUE`. Las filas que no tienen el campo cuentan como `NULL`.

### Funciones incluidas

| Función | Resultado |
|---|---|
| `COUNT`, `SUM`, `AVG`, `MIN`, `MAX` | Agregados |
| `STRING_AGG(t, separador)` | Junta textos de varias filas en uno; admite `ORDER BY` |
| `UPPER(t)`, `LOWER(t)`, `UNACCENT(t)` | Mayúsculas, minúsculas y texto sin acentos |
| `TRIM(t)`, `LTRIM(t)`, `RTRIM(t)` | Quitan los espacios de los dos lados, del principio o del final |
| `SUBSTRING(t, inicio, largo)` | Parte de un texto. La primera letra es la 1; sin `largo`, hasta el final |
| `LOCATE(buscado, t)` | En qué letra empieza un texto dentro de otro, o 0 si no está |
| `COALESCE(a, b, ...)` | El primero que no es `NULL` |
| `NULLIF(a, b)` | `NULL` si son iguales; si no, `a` |
| `ABS(n)`, `MOD(a, b)` | Valor sin signo y resto de la división |
| `LENGTH(v)` | Caracteres de un texto o bytes de un `BLOB` |
| `NOW()`, `CURRENT_TIMESTAMP`, `CURRENT_DATE` | Momento y fecha actuales |
| `TO_CHAR(valor, patrón)`, `DATE_TRUNC(campo, fecha)` | Formato de fechas y números, y truncar una fecha |
| `GEN_RANDOM_UUID()` | Un `UUID` nuevo |
| `GEN_KEY_PAIR()`, `ENCRYPT(t, publica)`, `DECRYPT(b, privada)` | [Cifrado de valores](#cifrar-un-valor) |

### Transacciones

```sql
BEGIN;
UPDATE pedidos SET total = 0 WHERE id = 11;
ROLLBACK;
```

`COMMIT` guarda los cambios. Sin `BEGIN`, cada instrucción es su propia transacción.

Varias transacciones pueden escribir a la vez si cambian filas distintas:

- **Misma fila o misma clave única:** la segunda espera a que termine la primera, hasta 10 segundos. Después sigue con el valor ya confirmado.
- **Transacciones largas:** si una lleva más de 10 minutos y otra la está esperando, su siguiente instrucción falla y se revierte entera. Mientras nadie la espere, puede durar lo que haga falta.
- **Dos que se esperan una a la otra:** se detecta enseguida. Una se revierte con un error y la otra continúa. Vuelve a intentar la que falló.
- **Lo que ves:** cada instrucción ve lo confirmado hasta ese momento, más tus propios cambios. Es el nivel `READ COMMITTED`, el normal en PostgreSQL.

Si lees un valor para cambiarlo después, bloquea la fila con `FOR UPDATE`. Así nadie la cambia entre las dos instrucciones:

```sql
BEGIN;
SELECT total FROM pedidos WHERE id = 11 FOR UPDATE;
UPDATE pedidos SET total = 90 WHERE id = 11;
COMMIT;
```

`FOR UPDATE` no admite `DISTINCT`, `GROUP BY` ni `UNION`, y necesita permiso de `UPDATE`. Con un `JOIN` bloquea las filas de todas las tablas, que deben tener clave primaria. Con `LIMIT` bloquea todas las filas que cumplen el `WHERE`.

Crear o cambiar tablas, usuarios o programas espera a que no haya otra transacción escribiendo. Si lo haces dentro de una transacción, las demás no pueden escribir hasta que termine. Lo mismo pasa con una que cambie más de 1000 filas.

## Programas

### Bloques anónimos y bucles

Un bloque se ejecuta una vez y no se guarda. Puede usar variables, condiciones y bucles, y si falla se deshace todo lo que hizo:

```sql
DECLARE suma DECIMAL(10,2) = 0;
BEGIN
    FOR i IN 2..5 DO
        INSERT INTO ventas.facturas VALUES (i, 2, i * 10);
    END FOR;
    FOR f IN (SELECT total FROM ventas.facturas WHERE cliente = 2) DO
        SET suma = suma + f.total;
    END FOR;
    SELECT suma;
END;
/
```

| Bucle | Qué hace |
|---|---|
| `FOR i IN 1..10 DO ... END FOR` | Repite con `i` de 1 a 10, los dos incluidos |
| `FOR f IN (SELECT ...) DO ... END FOR` | Una vuelta por fila. Sus columnas son `f.columna` |
| `WHILE condición DO ... END WHILE` | Repite mientras se cumpla |

También funcionan dentro de funciones, procedimientos y triggers. Si no necesitas variables, empieza el bloque con `DO BEGIN`. Dentro de un bloque no se pueden crear tablas, y un `BEGIN` solo abre una transacción.

### Funciones y procedimientos

Una función devuelve un valor y no puede modificar datos. Un procedimiento sí puede. `RAISE` detiene el programa con un error y deshace sus cambios.

```sql
CREATE FUNCTION con_iva(importe DECIMAL(10,2)) RETURNS DECIMAL(10,2) AS
BEGIN
    IF importe < 0 THEN RAISE 'Importe negativo: ' || importe;
    END IF;
    RETURN importe * 1.16;
END;
/
CREATE PROCEDURE pedir(nuevo INT, quien INT, importe DECIMAL(10,2)) AS
BEGIN
    IF NOT EXISTS (SELECT id FROM clientes WHERE id = quien) THEN
        RAISE 'No existe el cliente ' || quien;
    END IF;
    INSERT INTO pedidos (id, cliente, total) VALUES (nuevo, quien, con_iva(importe));
END;
/
CALL pedir(12, 2, 100);
SELECT con_iva(50);
```

También hay `IF ... ELSEIF ... ELSE`, [bucles](#bloques-anónimos-y-bucles), parámetros `OUT` y cursores con `OPEN` y `FETCH`. `CREATE OR REPLACE` sustituye un programa que ya existe.

### Paquetes

```sql
CREATE PACKAGE ventas AS
    FUNCTION descuento(x INT) RETURNS INT AS BEGIN RETURN x * 10 / 100; END;
    FUNCTION final(x INT) RETURNS INT AS BEGIN RETURN x - descuento(x); END;
END;
/
SELECT ventas.final(100);
```

### Triggers

```sql
CREATE TABLE bitacora (que TEXT);
CREATE TRIGGER anotar AFTER INSERT ON pedidos
BEGIN
    INSERT INTO bitacora VALUES ('Pedido ' || NEW.id);
END;
/
INSERT INTO pedidos (id, total) VALUES (13, 10);
SELECT que FROM bitacora;
```

Pueden ser `BEFORE` o `AFTER`, de `INSERT`, `UPDATE` o `DELETE`. `NEW` es la fila nueva y `OLD` la anterior.

### Tareas programadas

```sql
CREATE JOB limpiar SCHEDULE '0 3 * * *' AS DELETE FROM bitacora;
SELECT * FROM SYS_JOBS;
DROP JOB limpiar;
```

El horario es como en cron: minuto, hora, día, mes y día de la semana. Solo se ejecutan con la base abierta o el servidor en marcha.

## Usuarios y permisos

```sql
CREATE USER ana PASSWORD 'una-clave-larga';
GRANT SELECT, INSERT ON pedidos TO ana;
GRANT CREATE TABLE, CREATE PROCEDURE TO ana;
GRANT EXECUTE ON cobrar TO ana;
REVOKE INSERT ON pedidos FROM ana;
ALTER USER ana PASSWORD 'otra-clave-larga';                            -- un administrador
ALTER USER ana PASSWORD 'otra-clave-larga' REPLACE 'una-clave-larga';  -- la propia ana
DROP USER ana;
```

`CREATE USER ... PASSWORD '...' ADMIN` crea un administrador. Los demás solo pueden entrar a través del servidor, no abriendo el archivo. Los permisos de creación son `TABLE`, `PROCEDURE`, `TRIGGER` y `JOB`.

Un programa necesita los permisos de quien lo llama y los de su dueño. **Con `GRANT EXECUTE` bastan los del dueño:** `ana` puede llamar a `cobrar` aunque no pueda tocar las tablas que usa. Sirve para funciones, procedimientos y paquetes enteros. Dalo solo a programas que comprueben lo que reciben.

## Cifrado

| Qué | Cómo |
|---|---|
| El archivo de la base | AES-256-GCM en cada página. Detecta si alguien lo modifica |
| La conexión por red | TLS 1.3 y, dentro, AES-256-GCM con una clave de red que nunca se envía |
| Un valor concreto | X25519 (curva elíptica) y AES-256-GCM |

Se considera que AES-256 resiste a los ordenadores cuánticos. Las curvas elípticas no: un valor cifrado con `ENCRYPT` está protegido frente a ellos mientras siga dentro de la base, pero no si se saca de ella.

### Cifrar un valor

`GEN_KEY_PAIR()` devuelve un par de claves. Se cifra con la pública y solo se descifra con la privada:

```
SELECT GEN_KEY_PAIR();
CREATE TABLE tarjetas (id INT PRIMARY KEY, numero BLOB);
INSERT INTO tarjetas VALUES (1, ENCRYPT('4111 1111', 'CLAVE_PUBLICA'));
SELECT DECRYPT(numero, 'CLAVE_PRIVADA') FROM tarjetas;
```

La base no guarda la clave privada. Consérvala en otro sitio: sin ella, esos datos no se recuperan. No se puede buscar por el contenido de una columna cifrada.

## Registro de consultas

GeraSQL anota quién ejecutó cada instrucción, cuándo, cuánto tardó y si falló. Se lee como una tabla:

```sql
SELECT momento, usuario, duracion_ms, consulta FROM SYS_LOG ORDER BY momento DESC LIMIT 20;
SELECT usuario, COUNT(*) FROM SYS_LOG WHERE error IS NOT NULL GROUP BY usuario;
SELECT momento, consulta, error FROM SYS_LOG WHERE usuario = 'ANA' AND error IS NOT NULL;
```

- **Solo lo ven los administradores.** No se puede dar permiso a otros usuarios ni cambiar o borrar anotaciones con SQL.
- Las columnas son `momento`, `usuario`, `duracion_ms`, `error` y `consulta`. Si terminó bien, `error` es `NULL`.
- Las contraseñas se sustituyen por `***`, y también los textos de una instrucción que use `ENCRYPT` o `DECRYPT`. **El resto de los valores sí queda anotado**, incluidos los que se insertan.
- De un programa se anota la llamada, no cada instrucción de dentro. Las tareas aparecen como `JOB nombre`.
- Está cifrado en dos archivos junto a la base, `gerasql.db-log1` y `gerasql.db-log2`, de 64 MB cada uno como máximo. Al llenarse, se borra lo más antiguo.
- También se anotan las consultas rechazadas por falta de permisos. Los inicios de sesión no.
- En una base creada con una versión anterior, se activa solo al abrirla.
- Añade unos 8 microsegundos a cada consulta. Se nota en lecturas muy cortas dentro del mismo programa: en una prueba bajaron de 155 000 a 67 000 por segundo. Los cambios tardaron lo mismo.
- **Se puede apagar** arrancando GeraSQL con la variable de entorno `GERASQL_REGISTRO=no`: con Docker, `-e GERASQL_REGISTRO=no`; como servicio de Linux, `sudo systemctl edit gerasql`, añade `[Service]` y debajo `Environment=GERASQL_REGISTRO=no`, y reinicia. Sin registro no podrás saber quién hizo qué.

## Copias de seguridad

Desde la consola, como administrador:

```
EXPORT DATABASE TO 'copia.sql';
IMPORT DATABASE FROM 'copia.sql';
```

- El archivo se crea en el equipo desde el que te conectas y **no está cifrado**.
- Incluye tablas, datos, índices, claves, programas y tareas. No incluye usuarios ni permisos.
- Al importar, todo pasa a ser del administrador que importa. Por eso los programas y tareas de quien no es administrador van como comentarios: si no, se ejecutarían con permisos de administrador. Revísalos antes de quitarles los guiones.
- Las copias hechas con versiones anteriores no llevan esa protección. Revisa sus `CREATE` de programas y tareas antes de importarlas.
- La importación es todo o nada, y debe caber en memoria.

Para una copia cifrada, cierra la base o detén el servicio y copia el archivo `.db`. Si usas el servidor, copia también la carpeta de la llave, en otro sitio.

## Conectarse desde otro equipo

1. Instala el servidor indicando su IP y puerto, y abre ese puerto en el cortafuegos solo para tu red.
2. En el servidor, consulta la huella y la clave de red:

   ```
   sudo journalctl -u gerasql | grep huella
   sudo cat /var/lib/gerasql/llave/llave.red
   ```

3. En el otro equipo:

   ```
   java -jar gerasql-1.0-SNAPSHOT.jar -h 192.168.0.10 -p 5454
   ```

La primera vez hay que confirmar que la huella coincide y escribir la clave de red. Copia esa clave por un medio seguro, como SSH o una memoria USB. Las dos quedan guardadas en `.gerasql-servidores`, en tu carpeta personal.

## Copias en otros servidores

Una copia sigue a otro servidor y admite solo consultas. Sirve para repartir las lecturas y para tener los datos en otro equipo.

1. Prepara el segundo servidor como siempre. Su base no puede tener tablas: sus usuarios se cambian por los del principal.
2. Junto a su llave crea el archivo `llave.replica` (en Linux, `/var/lib/gerasql/llave/llave.replica`), que solo pueda leer su usuario del sistema, con los datos de un administrador del principal:

```
PRIMARIO=192.168.0.10:5454
HUELLA=AB:CD:...
CLAVE_DE_RED=...
USUARIO=ADMIN
PASSWORD=...
```

3. Reinícialo. Copia todo y después recibe cada cambio, normalmente en menos de un segundo. Si se corta la conexión, vuelve a conectarse y recibe solo lo que cambió.

- **Si se pierde el principal,** borra `llave.replica` en la copia y reiníciala: desde ese momento admite cambios. Hazlo tú: no hay relevo automático. Lo confirmado justo antes del fallo puede no haber llegado.
- Quien tenga el archivo `llave.replica` puede leer todos los datos del principal.
- El registro de consultas no se copia, y las tareas programadas solo se ejecutan en el principal.

## Programas hechos para PostgreSQL

GeraSQL también entiende el protocolo de PostgreSQL, así que se puede usar con librerías como `pg` de Node.js. Está apagado. Para encenderlo, arranca el servidor con la variable `GERASQL_POSTGRES=127.0.0.1:5432`:

```js
const pool = new Pool({ host: '127.0.0.1', port: 5432, user: 'admin', password, ssl: { rejectUnauthorized: false } });
const { rows } = await pool.query('SELECT * FROM clientes WHERE id = $1', [7]);
```

- **Es menos seguro que el puerto normal:** va con TLS y contraseña, pero sin la clave de red. Además, `rejectUnauthorized: false` no comprueba con qué servidor hablas. Úsalo en el mismo equipo o en una red de confianza.
- Los valores de `$1` viajan aparte del SQL: así no hay inyección.
- Tras un error, una transacción solo admite `ROLLBACK`, como en PostgreSQL.
- Los nombres entre comillas dobles no distinguen mayúsculas, y no pueden llevar espacios ni ser palabras reservadas.
- No hay `SAVEPOINT`, `COPY`, listas (`ANY($1)`) ni cancelación de consultas. `information_schema` solo tiene `tables` y `columns`, y las tablas `pg_` están vacías. Un ORM puede necesitar algo de esto: pruébalo antes.
- Está probado con `pg`. Los demás programas pueden funcionar, pero no se han probado.

## Usarlo desde Java

Con el jar en el classpath. La base en un archivo:

```java
try (Executor base = new Executor(Path.of("tienda.db"))) {

    char[] clave = System.getenv("CLAVE_BASE").toCharArray();

    if (base.sinUsuarios()) {
        base.crearAdministrador("admin", clave);
    } else if (!base.iniciarSesion("admin", clave)) {
        throw new IllegalStateException("Contraseña incorrecta");
    }

    System.out.println(base.execute("SELECT 1"));
}
```

O conectado a un servidor:

```java
try (Cliente cliente = new Cliente(new InetSocketAddress("192.168.0.10", 5454), huella, claveDeRed)) {
    if (cliente.iniciarSesion("ana", clave)) {
        cliente.execute("SELECT * FROM pedidos", System.out::print);
    }
}
```

El resultado es texto y todavía no hay parámetros. **No pegues en el SQL datos escritos por un usuario:** permitiría una inyección SQL.

## Usarlo desde otros lenguajes

Cada lenguaje tiene su conector, en un repositorio aparte con sus instrucciones y ejemplos en inglés y español.

| Lenguaje | Repositorio |
|---|---|
| Node.js y TypeScript | [`gerasql-node`](https://github.com/OmarAguilar22/gerasql-node) |
| Python | [`gerasql-python`](https://github.com/OmarAguilar22/gerasql-python) |
| Java | [`gerasql-java`](https://github.com/OmarAguilar22/gerasql-java) |
| PHP | [`gerasql-php`](https://github.com/OmarAguilar22/gerasql-php) |
| Go | [`gerasql-go`](https://github.com/OmarAguilar22/gerasql-go) |
| Rust | [`gerasql-rust`](https://github.com/OmarAguilar22/gerasql-rust) |
| Ruby | [`gerasql-ruby`](https://github.com/OmarAguilar22/gerasql-ruby) |
| C | [`gerasql-c`](https://github.com/OmarAguilar22/gerasql-c) |
| C++ | [`gerasql-cpp`](https://github.com/OmarAguilar22/gerasql-cpp) |

### Cómo funcionan

Un conector es una librería que se añade a tu aplicación. No abre el archivo de la base: habla por red con el servidor, que es el único que lo abre.

```
Tu aplicación ──> conector ──> red cifrada ──> servidor GeraSQL ──> gerasql.db
```

1. **Conecta** con TLS 1.3 y comprueba la **huella** del servidor. Si no coincide, no envía nada.
2. **Cifra** otra vez todo lo que envía con la **clave de red**.
3. **Inicia sesión** con un usuario de la base, que solo puede hacer lo que le permitan sus permisos.
4. **Envía el SQL** y convierte la respuesta en valores del lenguaje: una lista de filas en un `SELECT` y un mensaje en lo demás.

El servidor tiene que [escuchar por red](#conectarse-desde-otro-equipo). Todos los conectores piden los mismos datos:

| Dato | De dónde sale |
|---|---|
| IP y puerto | Los que indicaste al arrancar el servidor |
| Huella | La muestra el servidor al arrancar |
| Clave de red | Está en el archivo `llave.red` del servidor |
| Usuario y contraseña | Los de la base. Mejor uno con [permisos limitados](#usuarios-y-permisos) que el administrador |

Por ejemplo, en Python:

```python
import os
import gerasql

with gerasql.conectar(host='192.168.0.10', port=5454,
                      huella=os.environ['HUELLA'], clave_de_red=os.environ['CLAVE_DE_RED'],
                      usuario='ana', password=os.environ['CLAVE']) as db:
    filas = db.query('SELECT * FROM pedidos WHERE cliente = ?', nombre)
```

- **Los valores van aparte, con `?`.** El conector los escapa y evita la inyección SQL. En Node.js se escriben dentro de la consulta: ``db.query`... WHERE cliente = ${nombre}` ``.
- **Los tipos se conservan** en casi todos: un `INT` llega como número y `NULL` como el nulo del lenguaje. `DECIMAL` y las fechas llegan como texto, para no perder dígitos. En C y C++ todo llega como texto, salvo `NULL` y los bytes de un `BLOB`.
- **Reutiliza la conexión:** abrirla cuesta mucho más que una consulta, porque comprueba la contraseña. Abre una conexión al arrancar y compártela. Una transacción (`BEGIN`) es de la conexión entera: no la uses en una compartida. Si se corta, ábrela de nuevo.
- **Cada conexión atiende una consulta a la vez.**
- **El de Java incluye un driver JDBC y un dialecto de Hibernate**, con la API Criteria. No hay driver ODBC.

### Escribir otro conector

El protocolo está en [Cómo funciona por dentro](docs/como-funciona.md#el-protocolo). `ConectorCheck` arranca un servidor y ejecuta contra él las pruebas de un conector:

```
java -cp "target/classes;target/test-classes" com.gerasql.ConectorCheck node ../gerasql-node/prueba.mjs
```

## Límites

- El servidor admite 50 sesiones por red y otras 50 desde el propio equipo. Además, cada IP puede abrir 50 conexiones sin iniciar sesión, y recupera una por segundo. Iniciar sesión no gasta. En total caben 200 sin sesión: si llegan más, se cierran las más antiguas. Esto frena un ataque, pero no sustituye al firewall. Para cambiar las 50 sesiones, arranca el servidor con la variable `GERASQL_CONEXIONES=200`.
- Lo que devuelve una instrucción que cambia datos no puede pasar de 64 millones de caracteres. Un `SELECT` normal no tiene ese límite.
- Un corte de luz puede perder las últimas anotaciones del registro de consultas, pero no los datos.
- Las transacciones se reparten el trabajo por instrucciones: mientras una instrucción cambia filas, las de otras conexiones esperan a que acabe. Guardar en el disco no cuenta. Tampoco buscar las filas de un `UPDATE` o `DELETE` que recorre la tabla, salvo que su `WHERE` lleve una subconsulta o una función tuya.
- Una transacción puede ser más grande que la memoria: lo que no cabe va a un archivo temporal cifrado, `gerasql.db-tmp`. Sí deben caber las filas que cambia un solo `UPDATE` o `DELETE`, y la tabla al añadir una columna con `DEFAULT`, quitar una o cambiar su tipo.
- Si el programa no se cerró bien, al abrir se lee el archivo entero para comprobarlo. Si se cerró bien, cada página se comprueba al leerla.
- `LIKE 'abc%'` usa el índice de la columna, como en MariaDB. Si el patrón empieza por `%` o `_`, o sale de una columna o variable, recorre toda la tabla.
- Un índice sobre JSON es de un solo campo, y no se combina con otras columnas.
- Una columna se puede llamar `case` o `distinct`. Si detrás va un signo menos, un paréntesis u otro nombre, escribe su tabla delante: `tabla.distinct - 1`.

## Desarrollo

| Carpeta | Contenido |
|---|---|
| `lexer`, `parser` | Convierten el SQL en instrucciones |
| `interprete` | Planifica y ejecuta consultas y programas |
| `catalog` | Tablas, índices, usuarios y permisos |
| `storage` | Páginas, cifrado, WAL y árbol B+ |
| `servidor` | Instaladores e iconos |
| `docs` | [Cómo funciona por dentro](docs/como-funciona.md) |

Las pruebas son programas con `main` en `src/test`. Cada una escribe `OK` si todo va bien:

```
mvn test-compile
java -cp "target/classes;target/test-classes" com.gerasql.SqlCheck
```

En Linux, el separador es `:` en vez de `;`.

El trabajo pasa de `feature/trabajo` a `develop`, luego a `release/qa` para probarlo, y llega a `master` cuando es estable.

No subas al repositorio archivos `.db` ni `.db-log`, copias `.sql` ni la carpeta de la llave.

## Licencia

[MIT](LICENSE): cualquiera puede usarlo, modificarlo y distribuirlo.
