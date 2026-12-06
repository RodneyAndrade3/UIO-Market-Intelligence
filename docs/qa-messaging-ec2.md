# SCRUM-25: mensajería sobre la QA EC2

Propuesta para revisión, actualizada el 2026-12-03 sobre la base dev `ee544dabe8c3384017cde7853a717d6116b1cc71`, incorporando el release QA confirmado `d509ad4c26aa6ce8b6d96930d84c316d85f39158` y sus nuevos digests en el [paquete](qa-promotion-package.md). No es un despliegue ni una ampliación ya aceptada. La preparación original partió de `3c043e8b3ae6d7735f70f2b7bbacac183ef8af49`; se rebasaron únicamente sus tres commits después de retirar el merge `2daa98a`. PR [#17](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/pull/17), head `c7ce4e59f8672cda5d3b7abfa3f03bd8d2924802`, permanece intacto y en borrador. Esta rama toma sus herramientas de simulacro, no su workflow CI ni su Terraform EKS.

## Compatibilidad y capacidad adicional

Se preservan los dos hosts de MS-01/MS-02, sus roles/configuración aceptada, bases RDS, ALB público y activos retenidos. Usar las referencias de `runtime-ec2.future_messaging_attachment` para una extensión con estado propio y entradas explícitas; nunca aplicar `qa/runtime` EKS al lado de EC2 ni importar/mover sus recursos. La extensión podrá administrar solo sus recursos nuevos; las futuras reglas en SG de aplicaciones necesitan una única propiedad acordada con el agente de despliegue.

La entrega del agente de QA parcial ya está versionada en [qa-partial-handoff.json](qa-partial-handoff.json) y [qa-partial-release.md](qa-partial-release.md), recibida en el nuevo dev. Usar su VPC `vpc-01eb5955279fa97ea`, tabla privada `rtb-0bfd6c1d51dc0db54`, zona privada `Z05071371I4IXSJK51WMQ` y las dos subnets allí indicadas; no crear una VPC/zona/tabla paralela. MS-01 conserva `i-0432f2862cc74699d`, HTTPS `accounts-access.uio-qa.internal:8080` y SG `sg-08ba6d6a7f6009d67`; MS-02 conserva `i-029daa610be11b160`, gRPC mTLS `studies.uio-qa.internal:9091` y SG `sg-0b826d4ace2b57322`. Sus RDS siguen siendo los endpoints verify-full del handoff. Se consume esta evidencia del agente, sin volver a consultar ni modificar AWS desde esta rama. Una tercera AZ de brokers requiere capacidad/subnet nueva revisada, sin mover las dos aplicaciones.

| Del PR #17 | Reutilización / adaptación necesaria |
| --- | --- |
| Imágenes Kafka 4.1.2 / RabbitMQ 4.2.1 fijadas por digest, scripts de inicio, TLS, ACL literales y definiciones | Reutilizables como contrato y simulacro. Sustituir nombres `*.svc.cluster.local`, rutas de montaje y descubrimiento por DNS privado EC2 revisado. No copiar certificados sintéticos. |
| KRaft 3 votantes, topic 3 particiones/RF3/minISR2 y offsets RF3 | Conservar. Tres nodos de infraestructura adicionales, idealmente uno por AZ. Un Kafka y un Rabbit por nodo es infraestructura compartida; ningún microservicio adicional reside en los hosts de MS-01/MS-02. |
| Dos colas quorum Rabbit con tres miembros, confirms, persistencia y reentrega | Conservar. Identidad/nombre largo del nodo, cookie y datos completos deben persistir juntos. No convertir a cola clásica o quorum de uno/dos para ahorrar capacidad. |
| StatefulSets/PVC/Retain, PDB, Pod Identity, CSI y NetworkPolicy | No ejecutables sobre EC2. Traducir a systemd/contenedores supervisados, EBS retenido y montaje con UID correcto, roles de host/lectura privada y SG/firewall. Implementación y prueba EC2 pendientes. |
| NLB interno ECS y CIDR de subnets EKS | Opcional. EC2/ECS en la misma VPC puede usar endpoints Rabbit privados con reconexión probada; un NLB TCP interno 5671 da un nombre estable y conserva TLS de extremo a extremo. No usar ALB HTTP para AMQP ni terminar TLS antes de EXTERNAL. |
| n8n + adaptador, workflow y recuperación de sus bases | Reutilizar código/contratos. Una tarea Fargate adicional de 1 vCPU/2 GiB total, inicialmente desactivada; medir memoria y reconocer interrupción de singleton. Nueva RDS de automatización con bases/roles separados n8n y adapter; nunca reutilizar las dos bases de aplicaciones. |

Presupuesto inicial: **+3 t3.medium (6 vCPU/12 GiB)**, tres raíces cifradas de 30 GiB y **seis EBS gp3 de 20 GiB (120 GiB de datos)**, más automatización y su RDS. Los requests EKS anteriores (500m/1152 MiB por pareja, límites de 768 MiB por proceso) son referencia de laboratorio, no medición EC2. Reservar memoria para SO/Docker/SSM/logs; medir heap, RSS, GC, latencias, IOPS, espacio libre, CPUCreditBalance y consumo de créditos antes de aceptar tamaño. Alarmar discos, ISR<3, ISR<2, votantes, quorum, backlog, DLQ y callbacks fallidos. Tres nodos no dan aislamiento de fallo si dos están en la misma AZ: añadir una tercera subnet privada de plataforma en tercera AZ; la VPC actual solo tiene dos AZ. Revisar CIDR/ruta NAT/NACL y cuota de +6 vCPU, reemplazo, IPs y Fargate. No se necesita EIP por broker.

## Red privada y TLS

DNS propuesto: `kafka-{0,1,2}.<zona-privada>` y `rabbitmq-{0,1,2}.<zona-privada>`; alias/listado privado Rabbit para automatización. Cada endpoint Kafka anunciado debe ser resoluble y alcanzable desde MS-02: un solo balanceador de bootstrap no resuelve `advertised.listeners`. Certificados con SAN exactos de los nombres nuevos; hostname verification y mTLS obligatorios para clientes y peers. Emitir identidades independientes para cada broker, MS-02 y n8n. Conservar CA de distribución Erlang separada y usuarios n8n EXTERNAL/MS-02 PLAIN sobre mTLS. Puertos de gestión y AMQP plano cerrados.

| Origen → destino | TCP / propósito |
| --- | --- |
| SG MS-02 → SG Kafka | 9093, mTLS cliente; egress e ingress explícitos |
| SG Kafka → SG Kafka | 9094 y 9095, mTLS interbroker/controlador |
| SG MS-02 y SG automatización → SG Rabbit | 5671, AMQPS mTLS; n8n EXTERNAL, sin 5672/15672 |
| SG Rabbit → SG Rabbit | 4369 descubrimiento EPMD y 25672 distribución Erlang TLS; nunca desde aplicaciones |
| SG automatización → SG MS-01 | 8080 HTTPS privado, POST `/api/v1/notification-outcomes`, validación SAN/CA + HMAC |
| SG automatización → su RDS | 5432 verify-full, roles separados; sin acceso a RDS MS-01/MS-02 |
| Hosts/tarea → AWS y destino controlado | 443 por NAT existente o endpoints privados revisados; DNS/tiempo para validación TLS/HMAC |

Los SG no filtran rutas HTTP: el listener privado de MS-01 mantiene autenticación de rutas de usuario y verifica HMAC para callback. El adaptador usará `https://accounts-access.uio-qa.internal:8080/api/v1/notification-outcomes`, verificando el certificado del endpoint entregado. El usuario confirmó que `http://uio-qa-ec2-alb-474991024.us-east-1.elb.amazonaws.com` ya muestra la vista web sin login, alojada en MS-01 y sin recreación EC2: conservar listener/rutas/configuración/activos actuales. El handoff inicial sin listener público es histórico y no debe usarse para eliminar o cerrar esa entrada HTTP. Dominio/ACM y HTTPS siguen pendientes; el callback futuro debe permanecer en la conexión HTTPS privada, sin exponerlo ni sustituirlo por el HTTP de la vista. Probar conexiones desde origen autorizado y rechazos desde origen ajeno en la futura aceptación, sin cambiar la web en esta entrega. Firewall Docker debe conservar el bloqueo IMDS. Sustituir NetworkPolicy por controles EC2 efectivos; no considerar un render Kubernetes como evidencia de SG.

## Almacenamiento, permisos y activación

Cada volumen Kafka conserva logs, metadata KRaft, cluster/node/directory IDs y `__consumer_offsets`; cada Rabbit conserva todo `/var/lib/rabbitmq`, cookie y nombre original. Volúmenes cifrados y retenidos, sin DeleteOnTermination para datos; comprobar dispositivo/UUID/propietario antes de arrancar. Una EBS es zonal: reparación de miembro o restauración probada, sin forzar bootstrap/minoría. Drenar productores/consumidores, guardar ledger de IDs y offsets, detener todo el conjunto limpiamente, verificar parada antes de copiar, cifrar respaldo fuera de los hosts y probar restauración aislada. Exportar definiciones Rabbit no respalda mensajes. [RabbitMQ documenta la conservación del nombre de nodo y el respaldo con nodos detenidos](https://www.rabbitmq.com/docs/backup).

Secretos por propietario, versiones fijadas, lectura solo del bundle propio + KMS de su llave, montaje read-only desde almacenamiento volátil, claves de broker fuera de aplicaciones. En EC2 el rol del host es frontera: co-localizar Kafka/Rabbit comparte privilegio de host aunque los contenedores estén separados. Si se exige IAM por miembro, usar seis hosts o un mecanismo de aislamiento adicional revisado y recalcular coste/cuota. `LabRole` compartido de Academy es una excepción documentada, no aislamiento IAM. Verificar efectivamente SSM, ECR pull, SecretsManager GetSecretValue y KMS Decrypt; no crear/cambiar IAM aquí. ECS necesita roles de ejecución/tarea/PassRole permitidos. Logs sin bundles ni cuerpos reales. Custodiar `N8N_ENCRYPTION_KEY`, workflow/credential binding, recibos, outbox y nonce ledger junto a las bases; no importarlos/activarlos automáticamente.

El futuro principal de aprovisionamiento necesita permisos acotados a recursos nuevos para EC2/EBS (crear, adjuntar, etiquetar, snapshot), SG, RDS de automatización y ECS, más PassRole de roles ya permitidos; revisar los grants KMS que usan EBS/RDS. El operador de backup requiere S3 Put/Get de versiones y KMS Encrypt/Decrypt/GenerateDataKey para su conjunto, con custodia externa que no dependa solo de una llave del lab que pueda desaparecer. Separar esos permisos de los clientes Kafka/Rabbit y del rol de ejecución cotidiano. DNS privado y reglas en SG existentes tienen revisión/propiedad específicas; no se presuponen autorizados por poder leer inventario.

Bloqueo de aplicación actual: `runtime-ec2/host_service.py` exige `partial`, `delivery=false`, `qa-partial` y solo cinco campos del bundle. Rechaza stores Kafka/Rabbit y secreto HMAC. Una futura ampliación debe añadir un contrato full explícito, validar campos por propietario/montajes y cambiar release **en los mismos hosts**; no debilitar el contrato parcial. `review_plan.py` tampoco acepta full EC2 hoy, y el validador full de `validate_messaging.py` está ligado a nombres/contratos EKS: preparar validación EC2 específica y pruebas negativas, sin relajar la de EKS. El lanzador también fija `UIO_QA_STAGE=partial`/`UIO_DELIVERY_ENABLED=false` en el entorno del contenedor; modificar solo el YAML no activa full. Antes de activar el relay, cerrar intake, reconciliar los eventos QA pendientes con sus IDs/payload originales, verificar ACL/quorum/restauración y coordinar el cambio in-place con el responsable MS-01/MS-02. Esta rama no implementa esa integración ni modifica su pipeline.

## Verificación del callback firmado

Contrato real: `NotificationCallbackController.java` y `workflows/n8n/runtime/runtime.py`. HMAC-SHA256 en hexadecimal minúsculo sobre UTF-8 de:

```text
v1\nPOST\n/api/v1/notification-outcomes\nqa\n<TIMESTAMP>\n<NONCE>\n<BYTES EXACTOS DEL BODY>
```

No reserializar el body después de firmarlo. Enviar Content-Type application/json, `X-UIO-Timestamp` (epoch segundos, 10 cifras), `X-UIO-Nonce` UUID canónico y `X-UIO-Signature` (64 hex). Secreto de al menos 32 caracteres fuera de Git, mismo entorno QA en emisor/receptor, reloj sincronizado; ventana de antigüedad 300 s/futuro 30 s y body <=8192 bytes. El receptor compara en tiempo constante y persiste nonce antes del gRPC a MS-02. El secreto ausente mantiene callback deshabilitado (503).

Aceptación con estudio/notificación sintéticos reales de QA: firma válida → 200 y un único resultado asociado a los IDs originales en MS-02; nonce repetido → 409; body/firma/entorno alterado o fecha vencida/futura → rechazo 401 según contrato; malformed outcome → 400. Un reintento por respuesta perdida usa **nonce/firma nuevos, mismo resultado/commandId/notificationId**, 200 con replay lógico y sin segunda notificación. Resultado incompatible → 409; MS-02 indisponible → 503 y outbox durable, posterior recuperación. Verificar también rechazo de CA/SAN incorrectos, recepción privada y 404 por ALB público. Registrar ejecución n8n, recibo del destino controlado, entrega del callback y persistencia MS-02 por separado; un ack Rabbit no prueba los cuatro. `scripts/test_notifications.py` es la regresión local real (no certifica QA desplegada).

## Coste incremental de referencia

USD, Linux x86 us-east-1, tarifas de referencia consultadas el 2026-12-01; presupuesto, no factura ni tarifa garantizada. Para el cálculo se asume t3.medium 0.0416/h y gp3 0.08/GB-mes; confirmar catálogo regional antes del plan. [EC2 On-Demand](https://aws.amazon.com/ec2/pricing/on-demand/) y [ejemplo AWS de t3.medium](https://docs.aws.amazon.com/pdfs/prescriptive-guidance/latest/optimize-costs-microsoft-workloads/optimize-costs-microsoft-workloads.pdf), [EBS](https://aws.amazon.com/ebs/pricing/). Fargate 1 vCPU/2 GB: `(0.000011244 + 2*0.000001235)*3600 = 0.0493704/h`, según [ejemplo regional AWS](https://aws.amazon.com/fargate/pricing/).

| Incremento | Sesión total 6 h (arranque, prueba, drain, respaldo, restore) | 730 h / almacenamiento un mes |
| --- | --- | --- |
| 3 t3.medium | 0.7488 | 91.104 |
| Fargate 1 vCPU/2 GB singleton | 0.2962 | 36.0404 |
| 120 GB datos + 90 GB raíces gp3 | ~0.1381 si solo existen 6 h/730 | 16.80 retenidos |
| Subtotal anterior | ~1.1831 | 143.9444 |

**Subtotal incompleto**: añadir RDS automatización Multi-AZ/20 GB/backups (obtener cotización regional), snapshot EBS y recuperación duplicada, S3/custodia externa, KMS, secretos, logs/alarms, transferencia inter-AZ, NAT por GB, ECR y créditos T3. NLB interno opcional añade horas + NLCU si se elige. NAT/ALB/RDS de MS-01/MS-02 siguen en la base; no se vuelven a contar como creación de esta extensión, pero siguen facturando fuera de sesión. No hay ahorro EKS que contabilizar porque la QA EC2 no tiene EKS. Coste total aprobable pendiente de esos precios, volúmenes/retención/tráfico medidos y ventana real. Detener EC2 no elimina costes retenidos ni RDS/NAT/ALB. Custodia y restauración deben funcionar incluso tras reset del lab.

## Conexión de MS-02 para el primer envío en QA

La salida de MS-02 y la entrada de los brokers se revisan en sus respectivos estados de Terraform. Cada plan de red solo agrega TCP 9093 y 5671 entre los dos grupos de seguridad privados. Conservar `enable_studies_broker_delivery=false` durante la preparación. La versión de Secrets Manager con la identidad mTLS de MS-02 se prepara por separado y el servicio continúa fijado a la versión parcial.

Antes de habilitar el envío, capturar el estado del evento restaurado en PostgreSQL con la consulta de solo lectura que genera `python infra/terraform/qa/verify_studies_relay.py sql <event-id>`. Pasar el resultado por `database_snapshot` en el host para conservar una huella de la carga útil. Capturar los offsets finales de las tres particiones de `uio.qa.studies.StudyCreated.v1` y los contadores de la cola `uio.qa.n8n.study-registration.v1` y su DLQ. Usar comprobaciones pasivas de RabbitMQ y guardar la evidencia en una ubicación privada. Validar la captura con `python infra/terraform/qa/verify_studies_relay.py baseline before.json`.

Con la aprobación para activar el envío, regenerar el plan con la versión inmutable del secreto preparado y `enable_studies_broker_delivery=true`. Si las reglas ya existen, el plan debe actualizar solo el documento y la asociación SSM de MS-02 sobre la misma instancia. Suspender creaciones de estudios durante la prueba para atribuir el incremento de offsets al evento restaurado.

Con n8n apagado, tomar otra captura después de que MS-02 termine el procesamiento. `python infra/terraform/qa/verify_studies_relay.py verify before.json after.json` verifica el mismo evento y la misma carga útil, un registro nuevo en Kafka, un comando lógico con identificador determinista y un solo mensaje listo en RabbitMQ. La cola debe tener cero consumidores, la DLQ debe seguir vacía y no debe haberse producido un resultado de notificación. La medición de un solo registro físico corresponde a este ensayo controlado.

Si se necesita volver al modo parcial, regenerar el plan con `enable_studies_broker_delivery=false` y la versión anterior del secreto de MS-02. La reversión frena envíos futuros. Los mensajes y estados ya confirmados se conservan.
