# MS-Reservas

[![CI](https://github.com/Home-Rent-Solution/MS-Reservas/actions/workflows/ci.yml/badge.svg)](https://github.com/Home-Rent-Solution/MS-Reservas/actions/workflows/ci.yml)

Microservicio de **reservas** de [Home Rent Solution](https://github.com/Home-Rent-Solution) y el centro del flujo de negocio: cada reserva dispara eventos que procesan otros servicios. El inquilino reserva desde el detalle de una propiedad en el [frontend](https://github.com/HomeRentSolutionII/homerentsolution-web) y la sigue en **Mis reservas**; el administrador y el anfitrión las ven en el panel.

## Flujo de una reserva

```mermaid
flowchart LR
    I[Inquilino] -->|POST /reservas| R[MS-Reservas]
    R -->|reserva.creada| X{{reservas.exchange<br>RabbitMQ}}
    X --> P[MS-Pagos: pago pendiente]
    X --> L[MS-Limpieza: limpieza el día de salida]
    P -->|Webpay aprobado:<br>PUT /confirmar| R
    R -->|disponibilidad| PR[MS-Propiedades]
    R -->|aviso| M[MS-Mensajería: Mis mensajes]
```

Estados: **Pendiente → Confirmada → Finalizada**. Una reserva Pendiente o Confirmada se puede **Cancelar**.

## Reglas de negocio

- **Solo un inquilino reserva**, siempre a su nombre: el id se toma del correo de la sesión (cabecera `X-Usuario-Correo` del API Gateway), nunca del cuerpo.
- **Un inquilino bloqueado no puede reservar** (403), según MS-Inquilinos.
- La propiedad debe estar disponible y sin otra reserva en esas fechas.
- **Total = precio por noche × multiplicador de la temporada × noches**, con el precio de MS-Propiedades y la temporada de MS-Precios. Se guarda antes de publicar el evento, así MS-Pagos cobra el monto correcto.
- **Plazo de pago: 3 días.** Si se intenta confirmar después, la reserva se cancela sola.
- **Al confirmar** (lo hace MS-Pagos cuando Webpay aprueba el pago): la propiedad cambia su disponibilidad y el inquilino recibe el aviso en Mis mensajes.
- **Reembolso al cancelar:** 100 % si faltan más de 72 horas para la llegada, 50 % si faltan más de 24 y nada si faltan menos.
- Un inquilino ve solo sus reservas; el anfitrión y el administrador, todas.

## Eventos (RabbitMQ)

| Evento | Exchange | Lo procesan |
|---|---|---|
| `reserva.creada` | `reservas.exchange` | MS-Pagos (crea el pago pendiente) y MS-Limpieza (agenda la limpieza) |
| `reserva.cancelada` | `reservas.exchange` | MS-Pagos (cancela el pago con su reembolso) y MS-Limpieza (cancela la limpieza) |
| `reserva.finalizada` | `reservas.exchange` | Queda publicado para otros servicios |

MS-Reservas también escucha `pago.creado` y `pago.eliminado` de `pagos.exchange`.

**Si RabbitMQ no está encendido**, la reserva se crea igual y MS-Reservas avisa a MS-Pagos y MS-Limpieza directamente por OpenFeign. Así el sistema funciona también sin el broker, por ejemplo con el kit de arranque local.

## Endpoints

Base: `/api/v1/reservas`, a través del API Gateway (`http://localhost:8090`).

| Método | Ruta | Quién puede | Qué hace |
|---|---|---|---|
| POST | `/` | Inquilino | Crea una reserva Pendiente y publica `reserva.creada` |
| GET | `/` | Inquilino, anfitrión y administrador | Reservas (el inquilino recibe solo las suyas) |
| GET | `/{id}` | Inquilino, anfitrión y administrador | Una reserva por su id |
| GET | `/{id}/cliente` y `/{id}/admin` | Inquilino, anfitrión y administrador | Vista resumida, o enriquecida con propiedad, precio e inquilino |
| GET | `/estado/{estado}` | Inquilino, anfitrión y administrador | Reservas de un estado |
| GET | `/buscar?fechaInicio=&fechaFin=&ubicacion=&precioMin=&precioMax=` | Inquilino, anfitrión y administrador | Propiedades disponibles en esas fechas |
| PUT | `/{id}/confirmar` | Administrador y MS-Pagos | Confirma una reserva pagada |
| PUT | `/{id}/cancelar` | Administrador | Cancela con motivo y calcula el reembolso |
| PUT | `/{id}/finalizar` | Administrador | Finaliza una reserva confirmada |

También hay una versión con enlaces HATEOAS en `/api/v2/reservas`.

Ejemplo para reservar:

```http
POST /api/v1/reservas
Authorization: Bearer <token de un inquilino>
Content-Type: application/json

{ "idPropiedad": 1, "fechaInicio": "2027-01-10", "fechaFin": "2027-01-12" }
```

## Modelo de datos

Base `db_reservas`, tabla `reserva`:

| Columna | Tipo | Notas |
|---|---|---|
| `id_reserva` | BIGINT | Clave primaria, autoincremental |
| `id_propiedad` | BIGINT | Id en MS-Propiedades |
| `id_inquilino` | BIGINT | Id en MS-Inquilinos |
| `id_limpieza` | BIGINT | Id en MS-Limpieza |
| `estado_reserva` | VARCHAR | `PENDIENTE`, `CONFIRMADA`, `CANCELADA` o `FINALIZADA` |
| `fecha_reserva` | DATETIME | Cuándo se reservó |
| `fecha_inicio`, `fecha_fin` | DATETIME | Llegada y salida |
| `fecha_limites_pago` | DATETIME | Fecha de reserva + 3 días |
| `monto_total` | DECIMAL | Calculado al reservar |
| `monto_anticipo`, `numero_cuotas` | | Datos del pago |

## Comunicación con otros servicios (OpenFeign)

| Servicio | Para qué |
|---|---|
| MS-Propiedades (:8081) | Precio por noche, disponibilidad y cambio de estado |
| MS-Inquilinos (:8083) | Inquilino de la sesión y si está bloqueado |
| MS-Pagos (:8085) | Confirmar el pago; respaldo de los eventos |
| MS-Limpieza (:8086) | Respaldo del evento `reserva.creada` |
| MS-Mensajería (:8087) | Aviso de reserva confirmada |
| MS-Precios (:8088) | Multiplicador de la temporada |

A MS-Reservas lo consultan MS-Pagos, MS-Seguros, MS-Comentarios y MS-Limpieza.

## Cómo levantarlo

Requisitos: **Java 25** y **MySQL** (usuario `root` sin contraseña, o la URL en `SPRING_DATASOURCE_URL`). RabbitMQ es opcional (`SPRING_RABBITMQ_HOST`, por defecto `localhost:5672`).

```powershell
.\mvnw.cmd spring-boot:run
```

- Puerto: **8084**.
- Crea la base `db_reservas` si no existe y la primera vez carga 3 reservas de ejemplo: una Pendiente y una Confirmada del inquilino `inquilino@duoc.cl`, y una Cancelada.
- Swagger: el de todos los servicios en http://localhost:8090/swagger-ui.html.
- Para el sistema completo, ver el repo [Infraestructura](https://github.com/Home-Rent-Solution/Infraestructura).

## Pruebas

```powershell
.\mvnw.cmd test
```

44 pruebas con JUnit 5, Mockito y MockMvc (servicio, controlador y datos de ejemplo), con los demás servicios y RabbitMQ simulados. Se ejecutan solas en cada push con GitHub Actions.

## Tecnologías

Java 25 · Spring Boot 3.5.15 · Spring Data JPA · MySQL 8 · RabbitMQ (Spring AMQP) · OpenFeign · Eureka Client · Spring HATEOAS · springdoc-openapi (Swagger) · Lombok · JUnit 5 · Mockito · JaCoCo