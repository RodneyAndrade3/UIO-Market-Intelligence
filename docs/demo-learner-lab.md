# Entorno de main en el segundo Learner Lab

El entorno de main contempla cuatro instancias EC2 privadas con cuatro RDS PostgreSQL en
`us-east-1`. Usa datos sintéticos y un perfil de mensajería aislado con entrega
desactivada. La interfaz API se verifica mediante Session Manager. El plan de
CloudFront con origen S3 privado es optativo. Todo se revisa como variante de
laboratorio durante una sesión supervisada.

## Evidencia y alcance

| Trayecto | Evidencia | Resultado |
| --- | --- | --- |
| MS-01 → MS-02 en AWS QA | [Run de Service CI en qa](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/actions/runs/48699055503) · [Aceptación autenticada](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/actions/runs/48699055503/artifacts/16481747028) | 500 lecturas HTTP 200 en 100 s, 5 solicitudes/s, hasta 5 en vuelo, p95 76 ms, cero errores inesperados. El escenario E2E también verificó escritura y repetición idempotente. |
| MS-03 en CI sintética | [Carga y E2E de cuatro servicios en CI](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/actions/runs/48699055503/artifacts/16480331840) | 150 solicitudes en 30 s a 5/s, concurrencia 4, p95 máximo por operación 65 ms, cero errores inesperados. |
| MS-04 en CI sintética | [Carga y E2E de cuatro servicios en CI](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/actions/runs/48699055503/artifacts/16480331840) | 120 solicitudes en 30 s a 4/s, concurrencia 4, p95 máximo por operación 51 ms, cero errores inesperados. La prueba cubre CSV, publicación MS-04 → MS-03 y repetición con un único efecto en PostGIS. |
| Los cuatro en AWS QA | [Runbook de aceptación en QA](qa-four-service-release.md) | Pendiente de una ejecución conjunta autorizada en 4171. |

[SCRUM-15](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-15) y
[Confluence §06](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5701640)
definen la arquitectura, los controles de entrega y la operación institucional.
[SCRUM-20](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-20) exige aislamiento,
capacidad dedicada y una sesión recuperable. [SCRUM-28](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-28)
delimita el piloto geográfico y la evidencia manual/CSV. [PR #45](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/pull/45)
preparó los dos propietarios de expansión en AWS QA, [PR #46](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/pull/46)
preparó la entrega y el ensayo sintético conjunto, y
[PR #47](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/pull/47)
promovió dichos cambios a `qa`. Esta variante reutiliza los controles de host y
la preparación de archivos TLS del runtime EC2 de QA, la separación por dueño
y el ensayo de CI. El módulo `application-placement` contiene objetos Kubernetes
ligados a QA y queda disponible para la topología EKS institucional.

## Capacidad, cuotas y presupuesto

| Recurso | Tamaño y criterio inicial |
| --- | --- |
| EC2 de aplicación | 4 × `t3.medium` x86_64, 2 vCPU/4 GiB y raíz gp3 cifrada de 30 GiB por dueño, en una AZ. Cada contenedor tiene hasta 1,5 vCPU y 1.536 MiB, como en el runtime EC2 de QA, con margen para OS, Docker, SSM y el arranque JVM. T3 Standard evita cargos EC2 por excedentes y puede limitar CPU al agotar el saldo. Cada host tiene una base de 20 % por vCPU y gana 24 créditos/h. |
| MS-01 y MS-02 | Cada servicio usa RDS independiente `db.t3.micro`, 1 GiB y 20 GiB gp3. La referencia es el tamaño de QA y la carga autenticada acotada descrita arriba. |
| MS-03 y MS-04 | Cada servicio usa RDS independiente `db.t3.small`, 2 GiB y 20 GiB gp3, con margen para caché, índice espacial y transacciones de importación/repetición. PostGIS se habilita en MS-03. El ensayo sintético orienta el dimensionamiento y la medición en RDS sigue pendiente. |
| Cuotas y permisos | Confirmar 8 vCPU Standard disponibles y 2 adicionales si se aprueba sustituir un host con solapamiento, 4 instancias RDS y capacidad de 80 GiB gp3, 120 GiB EBS, 1 NAT Gateway y 1 EIP, 2 AZ para el grupo RDS, 1 VPC, 1 zona privada, 3 buckets, 2 claves KMS, 4 repositorios ECR y 8 secretos (4 RDS administrados). Verificar SSM, PassRole, restricciones por clase/región, versiones ordenables y efectivo saldo antes de reservar tiempo. |

Ejecutar primero el E2E, luego las rampas de 5/s, 5/s y 4/s en secuencia con
los mismos límites de duración y concurrencia. Detener la carga ante cinco
resultados inesperados, dos segundos de retraso de despacho o degradación de la
salud. El umbral inicial para aceptar la sesión es p95 por operación ≤ 2 s y cero
errores inesperados. Registrar CPU/CPUCreditBalance y RSS por host, reinicios,
latencia y conexiones del pool, CPU/FreeableMemory y créditos RDS, IOPS,
latencia/cola de disco y espacio libre. Cada servicio abre como máximo cinco
conexiones de aplicación por defecto. Medir también el pico de migración y
arranque con saldo de créditos bajo. Aplazar incrementos de concurrencia hasta
contar con esas métricas. [EC2 T3](https://aws.amazon.com/ec2/instance-types/t3/) ·
[Clases RDS](https://aws.amazon.com/rds/instance-types/)

Modelo en USD bajo demanda para Virginia, con 24 h encendidas como máximo
planificado durante una ventana de hasta 30 días. Las horas activas incluyen
arranque, aceptación, respaldo y cierre. Los importes usan tarifas de referencia
y una reserva para uso variable. Verificar en la segunda cuenta antes de operar.

| Concepto | Supuesto | 6 h activas | 24 h activas |
| --- | --- | ---: | ---: |
| EC2 | 4 × 0,0416/h | 1,00 | 3,99 |
| RDS PostgreSQL Single-AZ | 2 × 0,018 + 2 × 0,036/h | 0,65 | 2,59 |
| NAT + IPv4 | 0,045 + 0,005/h | 0,30 | 1,20 |
| EBS gp3 de sesión | 120 GiB × 0,08/mes prorrateado | 0,08 | 0,32 |
| RDS gp3 retenido | 80 GiB × 0,125/mes como supuesto conservador | 10,00 | 10,00 |
| KMS, secretos y zona privada | 2 × 1 + 8 × 0,40 + 0,50/mes | 5,70 | 5,70 |
| Variables y reserva | ECR hasta 10 GiB, S3 hasta 10 GiB, snapshots, solicitudes, datos NAT, créditos de CPU RDS y margen para preview estática acotada | 5,00 | 5,00 |
| **Total estimado** | Incluye un mes de recursos retenidos | **22,73** | **28,80** |

El costo variable por hora antes de EBS es USD 0,3244. A 730 h supera
USD 236 solo en EC2, RDS y NAT/IPv4. Revisar el gasto al iniciar y al cerrar
la sesión, y reservar al menos USD 20 de los USD 50 para el cierre y el costo
residual. La estimación presupone hasta 5 GB de tráfico NAT, hasta 1 GB servido
por la preview y volúmenes sintéticos pequeños. La consola de Learner Lab puede
mostrar cargos con demora. Los costos de servicios institucionales y suscripciones
externas requieren presupuesto aparte.
[EC2](https://aws.amazon.com/ec2/pricing/on-demand/) ·
[VPC](https://aws.amazon.com/vpc/pricing/) · [EBS](https://aws.amazon.com/ebs/pricing/) ·
[RDS](https://aws.amazon.com/rds/postgresql/pricing/) · [Clases regionales](https://cloudprice.net/aws/rds?filter=%5Edb%5C.t3%5C.&region=us-east-1) ·
[S3](https://aws.amazon.com/s3/pricing/) · [ECR](https://aws.amazon.com/ecr/pricing/) ·
[KMS](https://aws.amazon.com/kms/pricing/) · [Secrets Manager](https://aws.amazon.com/secrets-manager/pricing/) ·
[Route 53](https://aws.amazon.com/route53/pricing/) · [CloudFront](https://aws.amazon.com/cloudfront/pricing/)

## Revisión de los planes

Los dos roots están en [infra/terraform/demo](../infra/terraform/demo). El
primero prepara el bucket de estado, su clave KMS, versionado, bloqueo de
acceso público y exigencia de TLS. La única copia inicial de su estado local
debe guardarse cifrada en custodia separada con versionado y recuperación
verificados. El segundo usa el backend S3 con bloqueo nativo y una clave
distinta para datos. No comparten rutas, recursos, perfiles ni valores de QA.
El ejemplo de backend se completa en un archivo local ignorado.

```hcl
bucket              = "uio-main-ID_DE_LA_SEGUNDA_CUENTA-tfstate"
kms_key_id          = "ARN_DE_LA_CLAVE_DE_ESTADO_DE_LA_SEGUNDA_CUENTA"
allowed_account_ids = ["ID_DE_LA_SEGUNDA_CUENTA"]
```

Establecer el perfil explícito `uio-main`, región `us-east-1` y comprobar
`aws sts get-caller-identity --profile uio-main --region us-east-1`. Comparar
el identificador íntegro con el fijado por el responsable del segundo lab.
El proveedor y el backend deben usar esa misma cuenta, y ambos roots rechazan
el sufijo 4171. Restringir el rol de Terraform al bucket, clave de estado,
`main/terraform.tfstate` y el archivo de bloqueo `.tflock`. Verificar
la cuenta propietaria del bucket y de KMS antes de iniciar el backend. Guardar
el plan textual y binario reales en almacenamiento privado con su SHA-256,
SHA de código, región, hora y cuenta aprobada. El plan simulado usa
`init -backend=false` y no se reutiliza como plan de AWS.
[Backend S3 y permisos de bloqueo](https://developer.hashicorp.com/terraform/language/backend/s3)

| Configuración | Resultado previsto |
| --- | --- |
| `session_open=false` | VPC, subredes privadas, DNS privado, cuatro RDS, repositorios, secretos vacíos y buckets. No se crean EC2, NAT ni EIP. En una cuenta nueva los RDS arrancan al crearse. |
| `session_open=true` sin `release` | Añade cuatro hosts, un NAT y registros Route 53. Docker y SSM quedan disponibles para inicializar las bases. |
| Sesión abierta con `release` | Conjunto completo de digests ECR y versiones de bundles. Fija AMI y configuración; un cambio en el arranque reemplaza el host afectado. |
| `enable_web_preview=true` | CloudFront sirve objetos estáticos con HTTPS y OAC mediante SigV4. El bucket S3 bloquea acceso público y la política permite la distribución exacta. |

En la cuenta terminada en 4309, el 11 de diciembre de 2026, el perfil
`uio-main` asumió `voclabs`. La simulación de IAM para los cuatro roles
`uio-main-<servicio>` devolvió `implicitDeny` para crear el rol, asignarle
políticas y pasarlo a EC2. Para `LabRole`, el simulador permitió
`iam:PassRole` a EC2 y el ensayo de lanzamiento de cuatro instancias con
`LabInstanceProfile` devolvió `DryRunOperation`. AWS informó una cuota de
256 vCPU Standard bajo demanda en `us-east-1`. Las cuatro instancias requieren
8 vCPU. El panel de Learner Lab mostró USD 0 de USD 50 consumidos en esa consulta.

El responsable aprobó `LabInstanceProfile` con `LabRole` para los cuatro hosts
de la cuenta 4309 durante sesiones con datos e identidades sintéticos. Para
usar esa aprobación, fijar `allow_shared_academy_profile = true` y asignar
`LabInstanceProfile` a cada uno de los cuatro servicios en `instance_profiles`.
Terraform valida la cuenta y el ARN del perfil y del rol. Cada host comparte
los permisos de `LabRole`. Los datos reales requieren perfiles y roles
dedicados por servicio. La promoción de código y la ejecución de Terraform
requieren sus respectivas aprobaciones.

## Preparar y comprobar una sesión autorizada

1. Confirmar en la segunda cuenta roles/scopes, KMS y creación de grants,
   disponibilidad de SSM y del agente, cifra de cuota, VPC, EIP/NAT, Route 53,
   ECR, S3 y Postgres 17.7. Comparar la AMI oficial ECS-optimized AL2023 x86_64
   con la recomendación regional publicada en SSM y fijar el ID revisado.
   Verificar los perfiles elegidos y usar credenciales temporales. Para la
   sesión sintética aprobada en 4309, usar el perfil compartido indicado arriba.
   La separación institucional de privilegios requiere roles dedicados. Los
   contenedores tienen UID 10001 e IMDS bloqueado. Los hosts exigen IMDSv2 con
   un salto y conservan las credenciales AWS fuera de los contenedores.
2. Con los hosts base disponibles, abrir una sesión SSM autorizada al dueño de
   cada RDS. Para usar `psql` local, reenviar un puerto al RDS desde ese host
   con `AWS-StartPortForwardingSessionToRemoteHost` y usar
   `host=<DNS RDS> hostaddr=127.0.0.1 sslmode=verify-full` más su CA oficial.
   Usar la referencia de administrador solo para la inicialización. Crear el
   rol y contraseña dedicados y hacerle dueño de su base para Flyway. Revocar
   acceso de `PUBLIC` y verificar que el rol de aplicación carece de privilegios
   administrativos, de replicación y de creación de roles/bases. En
   `geography_db`, instalar `postgis` como administrador antes de ejecutar Flyway,
   verificar `postgis_full_version()` y revisar que se apliquen V1 y siguientes.
   El runner configura baseline 0 para que Flyway ejecute V1 aunque PostGIS haya
   creado objetos. Probar el rechazo de un intento cruzado de DB por SG y rol.
3. Preparar una CA privada nueva para main y cuatro certificados con SAN DNS
   `<servicio>.main.uio.internal` e identidad URI `spiffe://uio/ms-0N`, según
   el contrato de los binarios. MS-01, MS-03 y MS-04 necesitan EKU de cliente y
   servidor. MS-02 necesita EKU de servidor. Fijar CA, hostname, vigencia y
   propósito, y rechazar CA QA, cadenas inválidas y certificados de otro dueño.
   Crear el bundle de cada servicio por separado con `tlsCert`, `tlsKey`,
   `caCert`, `rdsCa` y `dbPassword`. MS-01 incluye `issuer`, `jwksUri` y
   `publishableKey` del Supabase independiente de main. El runner lee
   la versión aprobada de Secrets Manager, mantiene los archivos montados de
   solo lectura en memoria y genera JDBC con verificación completa del host.
   Registrar versiones, nunca valores. Los usuarios deben ser de prueba,
   invitados y habilitados con el emisor, algoritmo y expiración admitidos por
   MS-01. Usar perfiles y datos nuevos, sin copiar identidades de QA.
4. MS-01 ofrece HTTPS por el puerto local 8080. Abrir un túnel
   `AWS-StartPortForwardingSession` al host MS-01 y hacer la prueba TLS con
   `curl --cacert <ca-main> --resolve accounts-access.main.uio.internal:<puerto>:127.0.0.1`
   y el nombre DNS del certificado. Los otros dueños exponen solo gRPC/mTLS
   en 9091 a sus consumidores autorizados, y salud HTTP por loopback. El modo
   `test-main` de MS-02 usa el perfil sintético existente y deja los eventos en
   el outbox. MS-03 usa los lugares sintéticos del software. Comprobar inicio de
   sesión, alta/repetición de un estudio, descubrimiento acotado, evidencia
   manual o CSV, publicación y repetición sin un segundo efecto PostGIS,
   separación entre dueños, rechazo de identidades y la carga indicada.
5. Si se aprueba la preview, publicar exclusivamente el artefacto web del
   mismo run de QA, con un manifiesto de hashes y retiro programado. Comprobar
   HTTPS y que el origen directo deniega el acceso. El build web genérico de
   CI carece de la configuración específica de Supabase. La distribución
   muestra el frontend estático aprobado. Una app web autenticada de extremo
   a extremo requiere un build con configuración aprobada en el commit de QA,
   el dominio y endpoint API autorizados, y CORS/redirects verificados.

## Promoción y autorización

1. El PR de tarea sigue la [política del repositorio](../.github/workflows/README.md)
   y se integra hacia `dev` mediante squash. Promover por PR `dev → qa` con
   merge commit según esa política, tras autorización de QA, pues el workflow
   existente puede actualizar automáticamente los dos servicios QA en un push.
   Registrar el SHA del push de integración en `qa`, el run Service CI exacto,
   su resultado agregado, los cuatro JAR e imágenes, las pruebas sintéticas y
   la aceptación desplegada de los cuatro en 4171. Mantener separados los
   informes CI y AWS. Un PR verde o la promoción #47 dejan pendiente esa
   aceptación desplegada.
2. Conservar los cuatro `docker-<servicio>` de ese run y el `web-dist` si se
   usará. Las imágenes de CI caducan a los tres días y el artefacto web sigue
   la retención de su job. Descargar antes de que caduquen. Registrar ID del
   artefacto, `source-sha.txt`, SHA-256 del archivo y del JAR, e ID de imagen
   tras carga. Archivar por SHA y run aprobado en almacenamiento autorizado
   con control de escritura. Si se pierde un artefacto, un run de CI completo
   posterior necesita su propio registro y aceptación. Un rebuild desde main
   puede cambiar los bytes aunque el código coincida.
3. Con la aceptación terminada abrir, por el responsable, el PR `qa → main`
   con título `chore(SCRUM-20): promote qa to main` y merge commit estándar.
   Adjuntar el paquete del commit QA probado. Verificar el segundo padre de
   main y la igualdad de árboles con ese SHA. Si divergen, devolver el delta a
   QA para repetir el proceso de aceptación y generar el nuevo paquete.
   El SHA de integración en main y el SHA origen de los artefactos cumplen
   funciones distintas. El PR puede revisarse con el plan y la evidencia de QA
   antes de aprovisionar el entorno de main. El despliegue se autoriza por separado.
4. GitHub registra `workflow_dispatch` desde la rama predeterminada `main`:
   ni el workflow de revisión de esta propuesta ni el manual de cuatro servicios
   de QA pueden usarse hasta que sus archivos estén allí. Esto crea una
   dependencia circular si se exige ese manual para aceptar QA antes de la
   primera promoción. Acordar previamente con el responsable una ejecución
   QA manual fuera de Actions usando los operadores existentes y revisados de
   #45/#46 y las mismas comprobaciones del SHA/artefactos, o un PR separado de
   registro por la ruta normal con autorización específica. El PR de esta
   entrega se integra primero en dev. Una vez registrado en main, `Main release`
   admite una revisión manual de solo lectura que recibe el SHA y el run de QA.
   [Registro de workflows manuales](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)
5. Para un futuro despliegue, aprobar por separado la variante temporal, el
   SHA de main y de QA, hashes/digests, cuenta, ventana de gasto, plan de
   infraestructura, procedimiento de cierre y responsable. Usar un
   environment `main` protegido que admita solo main, con revisor y sin
   autoaprobación, si se implementa un job de despliegue ulterior. Con IAM
   disponible, usar un rol OIDC limitado a este repositorio/environment y
   verificar de nuevo el SHA de main y STS después de la aprobación. Con
   Academy sin OIDC verificable, ejecutar el procedimiento solo por un operador
   desde el perfil temporal `uio-main` y registrar la aprobación fuera del job.
   Publicar los archivos verificados sin reconstruir en los ECR de la segunda
   cuenta con tags inmutables y registrar el digest del manifiesto resultante
   para cada servicio. ECR QA no es destino ni rol de confianza de main.
   Cualquier creación de recursos, credenciales, imágenes, secretos o entrada
   DNS se autoriza para su plan y cuenta concretos.
   [Environments de GitHub](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments)

## GitHub Release de main

El push a `main` tras integrar un PR `qa → main` del mismo repositorio inicia
la publicación. Actions comprueba que el merge commit tiene como segundo
padre el SHA de QA y que ambos tienen el mismo árbol. Para publicar, selecciona
el run exitoso más reciente de Service CI disparado por un push de ese SHA a
`qa`. Exige el resultado global, el E2E sintético de los cuatro servicios,
Web CI y las cuatro imágenes. La aceptación en AWS QA sigue siendo evidencia
de aprobación del PR de promoción.

La GitHub Release usa el tag `main-<SHA completo del merge>` y publica las cuatro
imágenes `.tar.gz`, `web-dist.zip`, `SHA256SUMS` y `provenance.json`. El
manifiesto identifica el PR, los dos commits, el run y los IDs y hashes de los
artefactos de origen. Actions verifica los hashes de GitHub y de cada archivo
Docker. El paquete se publica con los mismos binarios producidos en QA y queda
visible según la visibilidad del repositorio.

El job de publicación crea primero un borrador y verifica los archivos subidos
antes de publicarlo. Si falla, revisar el run y reintentar sus jobs fallidos
mientras siga vigente el paquete intermedio. Los reintentos aceptan archivos
existentes con el mismo hash. Un tag o un archivo incompatible detiene la
publicación. Los artefactos de imagen del run de QA vencen a los tres días. Si
faltan o caducan antes de empaquetar, se necesita un run exitoso del mismo SHA
con su propio registro de aceptación. La revisión manual produce un informe
de solo lectura. El despliegue en AWS conserva su aprobación separada.
[Publicaciones en GitHub](https://docs.github.com/en/repositories/releasing-projects-on-github/about-releases)

## Cierre y recuperación

1. Cerrar la entrada SSM para participantes. Drenar operaciones en curso y
   guardar los IDs de recibos, efectos PostGIS y outbox pendiente. Hacer un
   snapshot manual único por base y un `pg_dump` por dueño, con TLS y versión
   de cliente compatible. Subir dumps cifrados al bucket de recuperación con
   la clave de datos. Guardar un manifiesto con versiones de objeto, hashes,
   snapshots, fecha, corpus sintético, SHAs y referencias de la entrega. Verificar
   hashes y restaurar al menos un conjunto de prueba aislado antes de retirar
   el runtime. Definir el vencimiento de las copias, verificar objetos
   versionados al expirar y conservar la última restauración verificada.
2. Revisar el plan de `session_open=false`. Solo deben salir EC2, sus raíces,
   NAT, EIP, ruta pública y registros de dueño. Deshabilitar la preview al
   cerrar su ventana autorizada. Confirmar que el plan conserva RDS, estado,
   claves, secretos, ECR, backups y sus redes. Detener las cuatro RDS de forma
   explícita en la segunda cuenta tras confirmar snapshots disponibles. AWS
   vuelve a arrancar un RDS detenido tras siete días. Inventariar diariamente
   hasta retirar el entorno o validar un cierre definitivo. Siguen cobrando
   almacenamiento, snapshots, repositorios, DNS, secretos y claves.
   [Parada temporal de RDS](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_StopInstance.html)
3. Reabrir con el mismo commit, lock, AMI, parámetros, digests y bundles fijados.
   Arrancar primero RDS, o restaurar snapshots/dumps en destinos aislados y
   volver a validar roles, TLS, esquema, PostGIS e integridad. Recrear los
   hosts y sus registros, ejecutar los smoke/E2E y repetir las operaciones
   idempotentes. Registrar el punto y duración de recuperación. Una cuenta
   reiniciada por el lab requiere recuperar las copias y artefactos de una
   custodia autorizada ajena a esa cuenta. El retiro definitivo de datos y
   claves protegidos requiere una revisión independiente.

## Pendientes del lab y de la institución

| Comprobación | Pendiente |
| --- | --- |
| Cuenta 4309 | STS, crédito mostrado, cuota Standard de EC2, AMI y clases RDS verificados. Renovar la sesión, comprobar la capacidad y el saldo antes de operar, y regenerar el plan revisado con el backend S3 definitivo. Validar los permisos efectivos para los recursos y las operaciones de la sesión. |
| Cuatro dueños | Aprobación y aceptación conjunta AWS QA; en main verificar digests, confianza mTLS, Supabase de prueba, aislamiento SQL, Flyway/PostGIS, carga en los tamaños elegidos y restauración. |
| Plataforma institucional | Validar EKS con nodos EC2/ASG, afinidad y réplica por servicio, rol de pod, ECS, acceso de bastión, API Gateway/VPC Link/ALB privado, Lambda y edge Cloudflare con controles de origen. La variante EC2/SSM no cubre la ruta institucional, alta disponibilidad Multi-AZ ni escalado. |
| Web y DNS | Probar CloudFront/S3 OAC en el lab si se habilita. Pendientes dominio/ACM institucional, frontend autenticado a través de la ruta aprobada, móvil y escritorio. |
| Mensajería y datos | Kafka, RabbitMQ, n8n con destino controlado, Valkey y MQTT institucional, monitoreo institucional, respaldo automatizado on-prem y objetivos RPO ≤ 24 h / RTO ≤ 4 h quedan pendientes. Los ensayos CI de brokers y n8n conservan su alcance local. |
| Aceptación académica | Autorizar el proveedor geográfico y su licencia/cuota, validar el piloto con fuentes permitidas y el inicio de sesión institucional con su IdP. El fixture geográfico, las identidades externas de prueba y la variante no certifican dichos requisitos. |
