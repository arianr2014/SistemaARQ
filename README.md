# Sistema Clínico y Farmacéutico NovaSalud - V3.2.1

## 1. Descripción General

El **Sistema NovaSalud V3.2.1** es una solución empresarial de salud desarrollada en **Java 17 / Jakarta EE 10** bajo una **Arquitectura Orientada a Servicios (SOA) Desacoplada**, contenerizada con **Docker Compose**.

El ecosistema distribuye sus capacidades de negocio en microservicios independientes conectados a través de un **Enterprise Service Bus (`novasalud-esb` con Apache Camel 4.4)**, coordina el flujo clínico transaccional (Cita → Pago → Consulta Médica → Prescripción → Dispensación POS en Farmacia) mediante un **Orquestador REST SOA (`novasalud-orchestrator`)** con recuperación automática ante fallos, aplica el patrón **Database-per-Service** con dos bases de datos MySQL 8.0 aisladas (`bd_citasmedicas_v321` y `bd_famacia`), e incorpora **observabilidad de logs en tiempo real con Dozzle**.

---

## 2. Tecnologías Utilizadas

- **Lenguaje / JDK:** Java 17 (Eclipse Temurin)
- **Plataforma Web:** Jakarta EE 10 (Servlet API 6.0, JAX-RS / Jakarta REST 3.1)
- **Enterprise Service Bus (ESB):** Apache Camel 4.4.0 (`camel-core-engine`, `camel-servlet`, `camel-http`)
- **Vistas Web:** JSP 3.0 / JSTL 3.0 / Bootstrap 5.3 / Bootstrap Icons
- **Seguridad & Tokens:** JSON Web Tokens (JJWT 0.11.5), BCrypt (`jbcrypt 0.4`), Tokens anti-CSRF, Control de Sesión Remoto (`session_version`), Filtros CORS
- **Pool de Conexiones JDBC:** HikariCP 5.0.1
- **Persistencia & BD:** JDBC nativo con Stored Procedures, MySQL Connector/J 8.0.33, MySQL 8.0
- **Formato de Comunicación Inter-Servicios:** JSON (`com.google.code.gson:gson:2.10.1` / Jackson)
- **Cliente HTTP REST:** `java.net.http.HttpClient` (Nativo Java 11+)
- **Documentación de APIs:** OpenAPI 3.0 / Swagger UI v5
- **Observabilidad y Trazabilidad:** Dozzle (`amir20/dozzle:latest`), Header distribuido `X-Correlation-ID`
- **Contenerización & Despliegue:** Docker + Docker Compose (9 contenedores)
- **Gestor de Construcción:** Apache Maven Multi-Módulo
- **Servidor de Aplicaciones:** Apache Tomcat 10.1+ (compatible con Jakarta EE 10)

---

## 3. Arquitectura del Proyecto (7 Módulos Maven + Docker + Observabilidad)

El proyecto está administrado por un POM Padre (`novasalud-parent`) compuesto por **7 módulos independientes**, más la infraestructura de base de datos, Docker Compose y observabilidad:

```text
SistemaARQ/
├── pom.xml                             # POM Padre Multi-Módulo Maven (7 módulos)
├── Dockerfile                          # Build multi-stage (Maven 3.9 + Tomcat 10.1 JDK 17)
├── docker-compose.yml                  # Orquestación de los 9 contenedores del ecosistema
├── docker/                             # Configuración Docker (api.properties y scripts init MySQL)
├── databaseMysql/                      # Scripts SQL Oficiales de las Bases de Datos
│   ├── v321/                           # Scripts de bd_citasmedicas_v321
│   ├── Farmacia/                       # Scripts de bd_famacia
│   └── PASOS_DESPLIEGUE_BASES_DATOS.md # Guía unificada de despliegue de BD
├── Diagramas/                          # Diagramas BPM/SOA y evidencias de ejecución
├── novasalud-esb/                      # Enterprise Service Bus (Apache Camel 4.4)
├── novasalud-orchestrator/             # Servicio Orquestador REST SOA + Resiliencia
├── novasalud-citas-api/                # Microservicio REST: Pacientes, Médicos, Citas y Pagos
├── novasalud-atencion-api/             # Microservicio REST: Registro Clínico e Historias Clínicas
├── novasalud-farmacia-api/             # Microservicio REST: Prescripciones, Inventario y Ventas
├── novasalud-citas-web/                # Frontend Web MVC para Citas y Atención Clínica
└── novasalud-farmacia-web/             # Frontend Web MVC para Recetas y Punto de Venta (POS)
```

### Topología y Puertos (Despliegue Docker Compose)

| Contenedor / Módulo | Tipo | Puerto Host | Context Path / URL Base | Base de Datos / Rol |
| :--- | :---: | :---: | :--- | :--- |
| **`novasalud-citas-web`** | Frontend MVC | `:8080` | `/novasalud-citas-web` | Consume APIs vía ESB |
| **`novasalud-farmacia-web`** | Frontend MVC | `:8081` | `/novasalud-farmacia-web` | Consume APIs vía ESB |
| **`novasalud-atencion-api`** | Microservicio REST | `:8082` | `/novasalud-atencion-api/api` | `bd_citasmedicas_v321` |
| **`novasalud-orchestrator`** | Orquestador SOA | `:8083` | `/novasalud-orchestrator/api` | *Stateless (Sin BD)* |
| **`novasalud-citas-api`** | Microservicio REST | `:8084` | `/novasalud-citas-api/api` | `bd_citasmedicas_v321` |
| **`novasalud-farmacia-api`** | Microservicio REST | `:8085` | `/novasalud-farmacia-api/api` | `bd_famacia` |
| **`novasalud-esb`** | Enterprise Service Bus | `:8086` | `/novasalud-esb/esb` | Enrutamiento, JWT, Content Enricher |
| **`novasalud-dozzle`** | Observabilidad | `:8888` | `/` | Logs en tiempo real de los contenedores |
| **`novasalud-mysql`** | Base de Datos | `:3307` | `mysql:3306` *(red interna)* | `bd_citasmedicas_v321` y `bd_famacia` |

---

## 4. Enterprise Service Bus (`novasalud-esb` — Apache Camel)

El módulo **`novasalud-esb`** implementa el bus de integración centralizado sobre **Apache Camel 4.4**, evitando el acoplamiento punto a punto entre los portales web, el orquestador y los microservicios de dominio.

### 4.1. Rutas Expuestas (`/novasalud-esb/esb/*`)

| Ruta en el ESB | Servicio Destino | Autenticación | Descripción |
| :--- | :--- | :---: | :--- |
| `GET /esb/health` | Interno (ESB) | Pública | Health Check JSON con el estado `UP` y rutas activas |
| `/esb/citas/**` | `novasalud-citas-api` | JWT *(excepto login)* | Enrutamiento a Pacientes, Médicos, Citas y Pagos |
| `/esb/atencion/**` | `novasalud-atencion-api` | JWT | Enrutamiento a Atenciones Médicas e Historias Clínicas |
| `/esb/farmacia/prescripciones/**` | `novasalud-farmacia-api` | JWT | Enrutamiento + **Patrón Content Enricher** en `GET` |
| `/esb/farmacia/**` | `novasalud-farmacia-api` | JWT | Enrutamiento a Medicamentos, Lotes, Stock y Ventas |
| `/esb/orquestacion/**` | `novasalud-orchestrator` | JWT | Enrutamiento al proceso orquestado de atención médica |

### 4.2. Políticas Transversales y Patrones EIP Implementados

1. **Trazabilidad Distribuida (`CorrelationIdProcessor`):** Verifica el encabezado `X-Correlation-ID` en cada petición; si el consumidor no lo envía, genera uno automáticamente (`ESB-YYYYMMDDHHMMSS-<uuid>`) y lo propaga hacia el servicio destino y en la respuesta.
2. **Seguridad Centralizada (`SecurityPolicyProcessor`):** Valida la firma HMAC-SHA256 del token Bearer JWT en el perímetro del bus antes de reenviar hacia los servicios internos.
3. **Auditoría de Integración (`AuditLogProcessor`):** Registra en consola (visible en Dozzle) el inicio, servicio destino, estado HTTP y tiempo de respuesta de cada mensaje que atraviesa el bus.
4. **Patrón Content Enricher (`PrescripcionContentEnricherProcessor`):** Al consultar prescripciones (`GET /esb/farmacia/prescripciones`), el ESB intercepta la respuesta de Farmacia y la enriquece automáticamente con los datos del **Paciente** (nombre y DNI) y del **Médico** (nombre y CMP) desde `citas-api` y el **Diagnóstico** desde `atencion-api`, con caché por petición y tolerancia a fallos.
5. **Manejo Estandarizado de Errores:** Si un microservicio destino está caído o excede timeout (`ESB_CONNECT_TIMEOUT_SECONDS=3`, `ESB_RESPONSE_TIMEOUT_SECONDS=15`), responde un JSON controlado **`503 SERVICIO_NO_DISPONIBLE`** (o **`502 ERROR_INTEGRACION`**).

### 4.3. Variables de Entorno del ESB (`EsbConfig.java`)

```env
CITAS_API_URL=http://citas-api:8080/novasalud-citas-api/api
ATENCION_API_URL=http://atencion-api:8080/novasalud-atencion-api/api
FARMACIA_API_URL=http://farmacia-api:8080/novasalud-farmacia-api/api
ORCHESTRATOR_API_URL=http://orchestrator:8080/novasalud-orchestrator/api
NOVASALUD_JWT_SECRET=NovaSaludSystemSecretKeyHMAC256BitsLongForSecureJwtTokenSigning2026UTP
ESB_CONNECT_TIMEOUT_SECONDS=3
ESB_RESPONSE_TIMEOUT_SECONDS=15
```

---

## 5. Flujo de Orquestación SOA y Resiliencia (`novasalud-orchestrator`)

Al finalizar una consulta médica, el frontend invoca al Orquestador a través del ESB (`POST /esb/orquestacion/atencion` → `POST /api/orquestacion/atencion`), ejecutando el siguiente flujo coordinado:

1. **Generación de Trazabilidad (`TraceService`):** Genera/propaga un encabezado único `X-Correlation-ID` (`CORR-YYYYMMDD-000001`) hacia todos los microservicios y logs de auditoría.
2. **Paso 1 — Validar Cita y Pago:** Consulta a `novasalud-citas-api` vía ESB (`GET /esb/citas/citas/{idCita}`). Verifica que la cita exista y que su estado de pago sea estrictamente `PAGADO` (de lo contrario retorna `ERROR_CITA_NO_PAGADA`).
3. **Paso 2 — Registrar Atención Médica:** Invoca a `novasalud-atencion-api` vía ESB (`POST /esb/atencion/atencion-medica`) para persistir el acto clínico (diagnóstico, síntomas, tratamiento, receta e indicaciones).
4. **Paso 3 — Transferir Prescripción con Resiliencia (Store & Forward):**
   - Si la atención incluye receta, envía los medicamentos a `novasalud-farmacia-api` vía ESB (`POST /esb/farmacia/prescripciones`) y actualiza el estado a `ENVIADO_A_FARMACIA`.
   - **Tolerancia a fallos:** Si Farmacia está caída o no responde, la atención médica **no se pierde**; se marca como `PENDIENTE_ENVIO_FARMACIA`.
   - **Recuperación Automática (`FarmaciaRetryListener`):** Un worker programado en segundo plano (`ScheduledExecutorService`, delay inicial 30s, frecuencia cada 2 minutos) detecta las atenciones en estado `PENDIENTE_ENVIO_FARMACIA` y reintenta automáticamente la entrega a Farmacia hasta lograr consistencia eventual (`ENVIADO_A_FARMACIA`), garantizando **idempotencia** (`409 Conflict` ante duplicados de `codigo_prescripcion`).
5. **Paso 4 — Despacho en POS de Farmacia:** Desde `novasalud-farmacia-web/prescripciones`, el farmacéutico puede hacer clic en **Despachar en POS**, precargando automáticamente datos del paciente y medicamentos en el carrito; al emitir la boleta (`sp_registrar_venta`), la prescripción pasa automáticamente a estado `ATENDIDA`.

---

## 6. Observabilidad y Trazabilidad en Tiempo Real (`novasalud-dozzle`)

El ecosistema incluye **`novasalud-dozzle`** (`amir20/dozzle:latest`), una interfaz web ligera de monitoreo de logs en tiempo real montada en modo solo lectura sobre el socket de Docker (`/var/run/docker.sock:ro`).

- **URL de Acceso:** `http://localhost:8888/`
- **Título configurado:** `NovaSalud SOA - Observabilidad y Trazabilidad`

### ¿Qué permite demostrar y monitorear en vivo?

1. **Trazabilidad End-to-End por `X-Correlation-ID`:** Al abrir en vista dividida los logs de `novasalud-orchestrator` y `novasalud-esb`, puedes seguir el mismo `CORR-...` desde el ingreso al Orquestador, pasando por el ESB hasta las APIs de Citas, Atención y Farmacia.
2. **Auditoría del Content Enricher:** Muestra en tiempo real cómo `novasalud-esb` enriquece las recetas de Farmacia consultando a `citas-api` y `atencion-api`.
3. **Prueba en Vivo de Caída y Auto-Recuperación:**
   ```bash
   # 1. Simular caída del microservicio de Farmacia
   docker stop novasalud-farmacia-api

   # 2. Registrar una atención con receta desde Citas Web
   #    -> En Dozzle se observará: "Farmacia API no disponible. Prescripción marcada como PENDIENTE_ENVIO_FARMACIA"

   # 3. Restaurar el microservicio de Farmacia
   docker start novasalud-farmacia-api

   # 4. Observar en Dozzle (novasalud-orchestrator) la ejecución automática de FarmaciaRetryListener
   #    -> "Atención ID X reintentada y actualizada a ENVIADO_A_FARMACIA"
   ```

---

## 7. Bases de Datos (Database-per-Service)

El sistema utiliza dos bases de datos MySQL 8.0 independientes (creadas e inicializadas automáticamente por Docker en el primer arranque):

1. **`bd_citasmedicas_v321`** (Dominio de Citas y Atención Clínica):
   * Usuario: `usuario_citas` | Contraseña: `ISO/IEC27001`
   * URL JDBC (local): `jdbc:mysql://localhost:3306/bd_citasmedicas_v321?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC`
   * Puerto expuesto en Docker: `localhost:3307` (`root` / `root`)
2. **`bd_famacia`** (Dominio de Farmacia, Inventario, Prescripciones y Ventas):
   * Usuario: `usuario_farmacia` | Contraseña: `Farmacia2026*`
   * URL JDBC (local): `jdbc:mysql://localhost:3306/bd_famacia?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC`

> Para consultar la guía detallada de ejecución y orden de scripts SQL, revisa:  
> 👉 [databaseMysql/PASOS_DESPLIEGUE_BASES_DATOS.md](databaseMysql/PASOS_DESPLIEGUE_BASES_DATOS.md)

---

## 8. Archivos de Configuración por Proyecto

Cada módulo soporta propiedades locales (`src/main/resources/`) y sobreescritura mediante variables de entorno / archivos en `docker/config/` al desplegar en Docker:

- **`docker/config/novasalud-citas-web/api.properties`:** Apunta Citas, Atención y Orquestador hacia el ESB (`http://esb:8080/novasalud-esb/esb/...`).
- **`docker/config/novasalud-farmacia-web/api.properties`:** Apunta el frontend de Farmacia hacia el ESB (`http://esb:8080/novasalud-esb/esb/farmacia`).
- **`novasalud-citas-api` / `novasalud-atencion-api` / `novasalud-farmacia-api` (`db.properties`):** Configuran HikariCP, URL JDBC y clave secreta JWT (sobreescritos por `DB_URL`, `DB_USER`, `DB_PASSWORD` y `NOVASALUD_JWT_SECRET` en `docker-compose.yml`).
- **`novasalud-orchestrator` (`orchestrator.properties`):** Configura URLs de servicios y JWT (en Docker apunta al ESB mediante variables `CITAS_API_URL`, `ATENCION_API_URL` y `FARMACIA_API_URL`).
- **`novasalud-esb` (`EsbConfig.java`):** Lee las URLs internas de los 4 servicios backend y timeouts desde variables de entorno.

---

## 9. Credenciales de Prueba del Sistema

### 9.1. Portal de Citas Médicas (`novasalud-citas-web`)
- **URL:** `http://localhost:8080/novasalud-citas-web/`
- **Contraseña universal:** `123456`

| Rol | Usuario | Contraseña | Uso sugerido |
| :--- | :--- | :---: | :--- |
| Administrador General | `administrador` | `123456` | Gestión completa de catálogos, horarios y usuarios |
| Recepcionista | `recepcionista1`, `recepcionista2` | `123456` | Registro de pacientes y agendamiento de citas |
| Cajero | `cajero1`, `cajero2` | `123456` | Cobro de citas médicas en caja |
| Médicos (`DOCTOR`) | `valeria.rojas`, `luis.herrera`, `camila.torres`, `marco.salas`, `ana.beltran`, `diego.munoz` | `123456` | Agenda médica, atención clínica, historias clínicas y prescripción |
| Dirección | `direccion` | `123456` | Reportes gerenciales y estadísticas |

### 9.2. Portal de Farmacia (`novasalud-farmacia-web`)
- **URL:** `http://localhost:8081/novasalud-farmacia-web/`
- **Contraseña universal:** `Farmacia2026*`

| Rol | Usuario | Contraseña | Uso sugerido |
| :--- | :--- | :---: | :--- |
| Administrador Farmacia | `admin` | `Farmacia2026*` | Gestión de inventario, lotes, proveedores, recetas y POS |
| Químico Farmacéutico | `qf_martinez` | `Farmacia2026*` | Revisión de prescripciones y despacho en POS |
| Técnico / Cajero | `cajero01` | `Farmacia2026*` | Ventas directas en Punto de Venta (POS) |

---

## 10. Compilación, Despliegue y Enlaces de Verificación

### 10.1. Opción Recomendada: Despliegue Completo con Docker Compose

**Requisitos:** Docker Desktop (con Docker Compose v2).  
*(En Windows, asegúrate de que IIS no esté ocupando los puertos `8085`/`8086`; de ser necesario, ejecuta `iisreset /stop` como Administrador).*

```bash
# Construir e iniciar los 9 contenedores (MySQL, 4 APIs/Orquestador, ESB, 2 Webs y Dozzle)
docker compose up -d --build

# Verificar estado de contenedores
docker ps

# Detener todos los contenedores (preservando datos de MySQL)
docker compose stop

# Volver a iniciar sin recompilar
docker compose start
```

### 10.2. Opción Manual: Maven + Apache Tomcat 10.1+

```bash
# Compilar los 7 módulos WAR desde la raíz
mvn clean package -DskipTests
```
Los artefactos se generan en `target/*.war` (`novasalud-citas-web`, `novasalud-citas-api`, `novasalud-atencion-api`, `novasalud-orchestrator`, `novasalud-farmacia-api`, `novasalud-farmacia-web` y `novasalud-esb`) para desplegarlos en `webapps/` de Apache Tomcat 10.1+.

### 10.3. Enlaces de Acceso y Verificación (Entorno Docker)

* **Portal Web Citas Médicas:** `http://localhost:8080/novasalud-citas-web/`
* **Portal Web Farmacia:** `http://localhost:8081/novasalud-farmacia-web/`
* **Visor de Logs en Tiempo Real (Dozzle):** `http://localhost:8888/`
* **ESB Apache Camel (Health Check JSON):** `http://localhost:8086/novasalud-esb/esb/health`
* **Swagger UI — Orquestador SOA:** `http://localhost:8083/novasalud-orchestrator/swagger`
* **Swagger UI — Citas API:** `http://localhost:8084/novasalud-citas-api/swagger`
* **Swagger UI — Atención API:** `http://localhost:8082/novasalud-atencion-api/swagger`
* **Swagger UI — Farmacia API:** `http://localhost:8085/novasalud-farmacia-api/swagger`
