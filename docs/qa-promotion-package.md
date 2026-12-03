# SCRUM-25: paquete de promoción pendiente

Actualizado el 2026-12-03 con el despliegue QA confirmado `d509ad4c26aa6ce8b6d96930d84c316d85f39158`. Rama `fix/SCRUM-25-messaging-recovery`, creada en copia separada desde dev `3c043e8b3ae6d7735f70f2b7bbacac183ef8af49` y rebasada sobre `ee544dabe8c3384017cde7853a717d6116b1cc71`. Se conservaron solo los tres commits propios, sin duplicar MS-01/MS-02. Respaldo local previo: `backup/SCRUM-25-messaging-before-dev-ee544da-20261202` en `f217872d224340d55c53ab3ce9cadca6448bdc9c`. El prefijo fix cumple SCRUM-37. Esta entrega publica la rama y propone revisión hacia dev; no integra/promueve ramas ni modifica el despliegue. PR #17 permanece intacto.

## Commits y artefactos

| Referencia verificada | SHA / evidencia |
| --- | --- |
| dev confirmado / base actual | `ee544dabe8c3384017cde7853a717d6116b1cc71`; corrección operativa y evidencia del agente QA parcial |
| Release QA vigente / fuente de imágenes | `d509ad4c26aa6ce8b6d96930d84c316d85f39158`; [Service CI y despliegue QA 47041084759](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/actions/runs/47041084759), push a qa, completed/success |
| Despliegue inicial, solo histórico | `f0f7975ad311dd1abfb2729f81a8f98fd3bd53c9`; sus digests fueron sustituidos por los del release QA vigente |
| Base original del simulacro | `3c043e8b3ae6d7735f70f2b7bbacac183ef8af49`; [Service CI 46728937359](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/actions/runs/46728937359) successful para ese SHA histórico, sin afirmar CI del nuevo head |
| QA EC2 anterior | `5a49fbcd27cc93c0765278c8988da61fde6cff17` (#20); Academy actual #21 en el SHA base |
| Mensajería segura integrada | `3dd910ec25dabde30127ba1f3e3d03a27dc695b9` (cliente MS-02); `bc7d980c0153e76afbfc113e525b2b7ef94ce24e` (contratos QA) |
| Flujo n8n/callback integrado | `ef94f559dd92179ac88610870e26e7b05db8d813` |
| PR #17, referencia de diagnóstico | `c7ce4e59f8672cda5d3b7abfa3f03bd8d2924802`, base `bc7d980c0153e76afbfc113e525b2b7ef94ce24e`; no cherry-pick de todo el PR ni integración |
| qa / main tras fetch del 2026-12-03 | qa `d509ad4c26aa6ce8b6d96930d84c316d85f39158`; main `2561bb6c9f8258b53ae36f2eb8da95ba8f1bef92`; esta rama no movió ninguna de ellas |

El rebase reprodujo patches idénticos (git range-diff): corrección `ba09d14` → `0f5b44d08d4e36c4e42a9b6b74141ef52bd8f477`; evidencia `39d8eb3` → `b529a1189767aad20d9de08f7fbeb2ea70c4cd68`; borrador `f217872` → `7ea1ac60b1631d552864609898e08929322fa0fe`. Mi rama no descendía de `2daa98a`: su límite real era `3c043e8`, por eso se usó `git rebase --onto origin/dev 3c043e8b3ae6d7735f70f2b7bbacac183ef8af49 fix/SCRUM-25-messaging-recovery`. Los commits propios actuales se enumeran con `git log --reverse --format='%H %s' ee544dabe8c3384017cde7853a717d6116b1cc71..fix/SCRUM-25-messaging-recovery`. Los resultados del 2026-12-01 siguen como evidencia histórica; la repetición posterior al rebase se registra aparte en `qa-broker-rebase-result.json`.

La [evidencia saneada posterior a la promoción](evidence/qa-post-promotion-verification.json) sustituye los digests iniciales como referencia de release. Se extrajeron solo campos no secretos de `qa-post-promotion-verification.json`, entregado por el usuario y verificado a `2026-12-03T05:27:29.570695+00:00`; SHA-256 del original privado: `da28afbe4e868105771977ad29050785d43dd06932e8f46803ce6a909fa14b6f`. El manifiesto aceptado coincide con la auditoría del commit. Ambos contenedores están running/healthy/readiness UP, UID 10001:10001, rootfs read-only y mensajería apagada; cambiaron imagen/contenedor sobre los mismos hosts, con cero reemplazos EC2. Esta rama lee esa evidencia y GitHub; no vuelve a consultar AWS ni ejecuta el despliegue.

El [handoff inicial](qa-partial-handoff.json) y la [aceptación privada original](qa-partial-release.md) siguen como evidencia histórica de red, endpoints y flujo funcional. Su hash es `650fb08e5bd39e68cbc0e73fb76485fbd9bc25985adbc325dbfcc2da00f30179`. Sus digests y pendientes de primera ejecución automática ya no describen el release vigente.

| Propietario / repositorio | Digest ECR vigente, fuente `d509ad4c26aa6ce8b6d96930d84c316d85f39158` |
| --- | --- |
| MS-01 / `uio/qa/accounts-access` | `sha256:ec53e929fcb9834e5ce47acbaaf006ad6119ab82aeafea7fca0161ccfe9da1c7` |
| MS-02 / `uio/qa/studies` | `sha256:1e9afe7405dc774b9116d5367726cc380ad77979778e3cc794656e4dc120c168` |

No hay aún digest ECR aceptado para n8n empaquetado QA ni adaptador. Los tres digests públicos del simulacro son distintos de los artefactos propios. Un image ID local, el hash de `image.tar.gz`, un tag SHA o las imágenes históricas de `docs/local-verification.md` no sustituyen el digest de manifiesto. La ejecución automática QA `47041084759` ya pasó y su release fue verificado; no es un pendiente. Esta rama no modifica el workflow del responsable.

## QA parcial: gate independiente

La entrega acepta API **privada** MS-01/MS-02 sobre los mismos dos hosts y RDS: autenticación real Supabase, HTTPS privado, gRPC mTLS/SPIFFE y DB verify-full. Reporta creación 201, replay 200, conflicto 409; estudio/evento/recibo originales conservados tras reinicio y cambio de imagen, con una fila outbox QA **PENDING, attempts=0**, sin publicación ni lease. Ambos contenedores cambiaron sin reemplazar EC2; readiness, logs y plan final sin cambios fueron comprobados por el otro agente. Brokers/n8n siguen apagados y no hay afirmación de notificación.

La aceptación vigente incluye el despliegue automático de los dos servicios, su salud y la conservación de hosts, según la evidencia posterior a promoción. El flujo autenticado y la conservación del evento se aceptaron en el despliegue inicial; el nuevo JSON comprueba salud/despliegue y no certifica una repetición de ese flujo funcional con `d509ad4`.

El usuario confirmó el 2026-12-03 una vista web visible en `http://uio-qa-ec2-alb-474991024.us-east-1.elb.amazonaws.com`, **sin inicio de sesión**, alojada en MS-01 sin recrear EC2. Se conserva esa configuración, sin separar la web a otro host ni modificar listener, rutas, activos o contenedores desde esta rama. La visibilidad web procede de esa confirmación; no se atribuye al JSON de salud de servicios. HTTP visible no certifica HTTPS ni un recorrido web autenticado.

Pendientes separados: dominio/ACM y HTTPS público, recorrido autenticado público del release vigente, restore cifrado independiente de ambas bases con ledger, y presupuesto/aceptación del alcance restante. No se vuelve a exigir una primera ejecución automática ya confirmada. Las versiones de bundles, configuración/activos web y recibos detallados permanecen bajo custodia del responsable. QA parcial no habilita brokers/n8n ni declara QA completa.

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

Para una futura etapa de mensajería, la base de reversión preparada es el release QA **d509ad4 y sus digests vigentes**, junto con los bundles protegidos y la configuración/activos de la vista HTTP en MS-01. Los digests iniciales no son el objetivo de reversión por defecto. Preservar esa web durante cambios de mensajería; antes de cualquier liberación posterior, custodiar también su configuración y comprobar que continúa visible sin añadir login. Esta rama no ejecuta esa reversión ni cambia la web.

Ante fallo, cerrar intake y detener nuevos productores/consumidores/n8n con recibos/outbox persistidos; conservar recursos y datos nuevos para investigación. Reconciliar incertidumbre con IDs originales y destino antes de reintentar. Si es solo configuración/imagen compatible, restaurar los digests y bundles previamente aceptados **en los mismos hosts**, mediante el mecanismo SSM del responsable, y repetir readiness/TLS/seguridad/API. No cambiar Terraform para reemplazar DB/hosts. Retirar la activación de delivery no borra outbox; un retorno a parcial exige comprobar cómo quedan trabajo in-flight y callbacks, no basta cambiar una variable.

Si hay incompatibilidad/corrupción, restaurar el conjunto coherente a destinos **nuevos, vacíos y aislados**, con misma versión broker/node IDs y claves, verificar offsets/pending/receipts/dedup y luego revisar cutover. No resetear offsets, purgar colas, regenerar command IDs, force_boot/reset de Rabbit ni reformatear Kafka. No restaurar una DB vieja sobre la actual ni rebobinar solo brokers mientras recibos/outbox siguen adelantados. Migraciones DB: comprobar compatibilidad hacia atrás o usar restore revisado; no hay down-migration automática certificada. Reanudar ingreso solo tras reconciliación, smoke sintético y aceptación de reversión. Cambios SG/DNS/estado/cutover son revisiones separadas; esta preparación no los ejecuta.
