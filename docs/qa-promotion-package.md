# SCRUM-25: paquete de promoción pendiente

Fecha: 2026-12-01. Rama `fix/SCRUM-25-messaging-recovery`, creada en copia separada desde dev `3c043e8b3ae6d7735f70f2b7bbacac183ef8af49`. El prefijo fix cumple la política SCRUM-37 del repositorio. No se integra/promueve ninguna rama. PR #17 y despliegue GitHub → QA ajeno permanecen intactos.

## Commits y artefactos

| Referencia verificada | SHA / evidencia |
| --- | --- |
| dev base de esta rama | `3c043e8b3ae6d7735f70f2b7bbacac183ef8af49`; [Service CI 46728937359](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/actions/runs/46728937359) successful para ese SHA |
| QA EC2 anterior | `5a49fbcd27cc93c0765278c8988da61fde6cff17` (#20); Academy actual #21 en el SHA base |
| Mensajería segura integrada | `3dd910ec25dabde30127ba1f3e3d03a27dc695b9` (cliente MS-02); `bc7d980c0153e76afbfc113e525b2b7ef94ce24e` (contratos QA) |
| Flujo n8n/callback integrado | `ef94f559dd92179ac88610870e26e7b05db8d813` |
| PR #17, referencia de diagnóstico | `c7ce4e59f8672cda5d3b7abfa3f03bd8d2924802`, base `bc7d980c0153e76afbfc113e525b2b7ef94ce24e`; no cherry-pick de todo el PR ni integración |
| qa / main al consultar GitHub | ambos `2561bb6c9f8258b53ae36f2eb8da95ba8f1bef92`; refrescar antes de cualquier futura revisión |

Corrección del simulacro: `ba09d146c0227bd0297fa1abfc6c5b6b8c301e7d`. Los commits de esta entrega se enumeran con `git log --reverse --format='%H %s' 3c043e8b3ae6d7735f70f2b7bbacac183ef8af49..fix/SCRUM-25-messaging-recovery`. El informe del simulacro acompaña el código. `qa-promotion-manifest.json` distingue imágenes ejecutadas localmente de artefactos desplegables. Los tres digests de terceros se comprobaron con Docker RepoDigests; no son digests ECR de los microservicios.

No hay en este paquete un digest ECR comprobado para MS-01, MS-02, n8n empaquetado QA o adaptador. Tampoco existe digest desplegable demostrado por el SHA del código, un image ID Docker local, el hash de `image.tar.gz` de CI o las imágenes históricas de `docs/local-verification.md`. El workflow actual construye/exporta imágenes sin publicación. El responsable de la liberación deberá adjuntar el manifiesto de registro exacto y comprobar source → build → ECR → contenedor QA; esta rama no publica imágenes ni cambia su workflow.

## QA parcial: gate independiente

Acepta solo MS-01/MS-02 sobre dos hosts dedicados con sus RDS: STS/cuenta/región, versión de estado/topología, hosts/AMI/SSM, digest y bundle exactos, DNS privado, HTTPS público/allowlist y gRPC mTLS/SPIFFE, JWT/sesión/propietario y roles DB verify-full. Crear estudio sintético → 201; repetir misma clave/payload → 200 + Idempotency-Replayed; conflicto → 409; identidades inválidas/otro dueño → rechazo. Persistencia tras reinicio con una fila outbox QA original **PENDING, attempts=0**, sin publicación ni lease. Callback público 404, delivery apagado, sin afirmación de notificación.

Evidencia pendiente aquí: ECR/SSM/imageIDs y versiones de bundle de la liberación efectiva; host placement y controles de red/grants observados; resultados API de la QA real; restore cifrado independiente de ambas bases y ledger reconciliado; aceptación/firmas del responsable y presupuesto real. El otro agente es responsable de despliegue y pruebas MS-01/MS-02. CI y contratos offline no sustituyen esta evidencia. Un gate parcial aceptado no habilita brokers/n8n ni declara QA completa.

## QA completa de mensajería: gate adicional

1. Revisar la [adaptación EC2](qa-messaging-ec2.md), capacidad/coste completos y excepciones (singleton automation, una réplica por MS, IAM Academy). Implementar/revisar extensión full EC2 y montaje de secretos, sin reemplazar hosts/bases aceptados; hoy el contrato full EC2 está bloqueado. No aplicar el root EKS como alternativa implícita.
2. Verificar tres votantes Kafka, tres particiones/RF3/ISR3/minISR2, offsets RF3 y ACL por principal; dos colas Rabbit con tres miembros reales, confirms, mandatory, persistencia, DLQ y EXTERNAL; negativos CA/SAN/identidad/permisos; una pérdida de miembro y retorno a quorum completo. Adjuntar mediciones de capacidad/alertas.
3. Verificar desde MS-02/tarea los DNS/SG/listeners reales y callback HTTPS privado; probar ruta rechazada por Internet y acceso DB cruzado denegado. Verificar secretos propios/montajes, claves n8n/credencial nativa AMQPS, binding explícito y workflow importado/activado de forma supervisada.
4. Cerrar intake y reconciliar ledger QA parcial, preservar eventId/commandId/studyId/notificationId y payload; backup coordinado. Activar relay in-place solo después del gate broker. Probar sign-in → crear → outbox → Kafka → consumidor → Rabbit → n8n → destino controlado → callback HMAC → MS-01 → MS-02. Repetir ante fallos/reinicio sin nuevas identidades lógicas. Registrar por separado ack, recibo y resultado persistido.
5. Respaldar/restaurar fuera de los hosts el conjunto coherente: dos DB de MS, DB n8n/adapter, nonce/recibos/outbox, claves n8n, workflow/credenciales, los seis datos/identidades de brokers, offsets y ledger. Comparar inventarios/IDs/hash/offsets, pendientes y deduplicación. Este simulacro local no prueba cifrado/custodia off-site ni restauración AWS.
6. Adjuntar aceptación funcional/E2E/carga acotada (suite actual: 500 peticiones/100 s, no lanzar carga ilimitada), seguridad, recuperación y matriz plataforma. Web empaquetado/desktop/mobile y producción requieren evidencia propia cuando existan; API QA no certifica esas plataformas. El diseño EC2 con una réplica/MS no cumple el anterior HPA/failover multirréplica: excepción explícita o trabajo adicional, nunca marcar ese criterio passed por el quorum de brokers.

Falta para QA completa: implementación full EC2, permisos/cuota/tercera AZ/emisión TLS privada, red/endpoints y volúmenes reales, imágenes QA de automatización, mediciones/precio completo, workflow activo revisado, E2E firmado y recuperación cifrada off-site con el ledger de aplicaciones. El simulacro corrige un gate local del PR #17; no cierra estas dependencias.

## Secuencia futura dev → qa → main

Toda ejecución requiere autorización separada. Revisar esta rama con checks aplicables y política SCRUM-37; resolver hallazgos antes de integrar a dev. Refrescar SHA/refs actuales y anotar SHA de integración, sin asumir que el head de esta rama será el SHA de dev. Construir/publicar cada propietario por separado en el flujo del responsable. Adjuntar digests de manifiesto, plataforma/arquitectura, provenance/source, versión de configuración/secretos (referencias, nunca bytes) y logs/resultados saneados con checksum y fecha.

Proponer PR dev → qa con alcance explícito **partial** o **full** y referencias al release probado. El gate parcial puede aprobar solo su alcance mientras mensajería permanece pendiente. Capturar estado previo antes de liberar en QA y los contenedores efectivamente ejecutados después; no reconstruir entre QA y promoción. Solo tras aceptación del alcance y revisión de excepciones proponer qa → main con exactamente los digests aceptados y plan de producción/configuración/recuperación propios. El gate full queda cerrado si falta cualquiera de sus pruebas. Las limitaciones de required checks del plan GitHub se documentan y revisan manualmente; no se debilitan protecciones. Nada aquí certifica despliegue ni aceptación productiva.

## Reversión preparada, ejecución pendiente

Antes de cambio registrar release anterior, digests y versiones fijadas de bundles/workflow, hosts/volúmenes/DB y backups cifrados/ledger con checksum; capturar offsets por partición/grupo y backlog. Sin esta ficha no hay rollback ejecutable verificable. No se inventa una versión anterior si QA aún no tiene release aceptado.

Ante fallo, cerrar intake y detener nuevos productores/consumidores/n8n con recibos/outbox persistidos; conservar recursos y datos nuevos para investigación. Reconciliar incertidumbre con IDs originales y destino antes de reintentar. Si es solo configuración/imagen compatible, restaurar los digests y bundles previamente aceptados **en los mismos hosts**, mediante el mecanismo SSM del responsable, y repetir readiness/TLS/seguridad/API. No cambiar Terraform para reemplazar DB/hosts. Retirar la activación de delivery no borra outbox; un retorno a parcial exige comprobar cómo quedan trabajo in-flight y callbacks, no basta cambiar una variable.

Si hay incompatibilidad/corrupción, restaurar el conjunto coherente a destinos **nuevos, vacíos y aislados**, con misma versión broker/node IDs y claves, verificar offsets/pending/receipts/dedup y luego revisar cutover. No resetear offsets, purgar colas, regenerar command IDs, force_boot/reset de Rabbit ni reformatear Kafka. No restaurar una DB vieja sobre la actual ni rebobinar solo brokers mientras recibos/outbox siguen adelantados. Migraciones DB: comprobar compatibilidad hacia atrás o usar restore revisado; no hay down-migration automática certificada. Reanudar ingreso solo tras reconciliación, smoke sintético y aceptación de reversión. Cambios SG/DNS/estado/cutover son revisiones separadas; esta preparación no los ejecuta.
