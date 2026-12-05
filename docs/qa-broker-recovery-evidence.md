# SCRUM-25: evidencia del simulacro de brokers

Fecha: 2026-12-01. Datos, identidades TLS, contraseñas, cookie, cluster y mensajes **sintéticos**. Docker local con red interna de nombre aleatorio, sin publicar puertos; ningún recurso AWS. El fixture elimina solo sus contenedores/volúmenes/red. No incluye secretos, PKI ni copias de datos en Git.

## Qué pasó al reproducir PR #17

Se extrajeron únicamente `infra/terraform/qa/brokers/*` y `test_brokers.py` del head `c7ce4e59f8672cda5d3b7abfa3f03bd8d2924802` sobre dev `3c043e8b3ae6d7735f70f2b7bbacac183ef8af49`. No se extrajo su workflow, Terraform ni modificaciones globales de tooling. El primer comando real ejecutó ocho pruebas: siete pasaron y el simulacro falló en 213.678 s con `Broker did not stop cleanly before backup`.

Observación antes de limpiar el fixture: Kafka 0 y 1 salieron 143, Kafka 2 salió **137**, OOMKilled=false; Rabbit salió 0. Tras matar/reiniciar un miembro, el código daba por recuperado al proceso apenas `docker start` regresaba. Al cerrar los otros dos Kafka, el miembro 2 seguía en elecciones sin mayoría y sin high watermark; Docker lo mató al agotar 60 s. Ese plazo también era inferior a los cinco minutos que Kafka 4.1.2 permite al apagado controlado antes del cierre local de logs. [KafkaBroker.scala](https://github.com/apache/kafka/blob/4.1.2/core/src/main/scala/kafka/server/KafkaBroker.scala) y [BrokerServer.scala](https://github.com/apache/kafka/blob/4.1.2/core/src/main/scala/kafka/server/BrokerServer.scala).

Se detectó además un orden incorrecto: el guard de salida se evaluaba dentro del bucle **después** de crear/copiar backups/restores, y ya podía haberse recreado un miembro antes de rechazar otro. El rechazo era correcto; adelantar copias y recreaciones era incorrecto. La reproducción no certifica restauración ni demuestra pérdida de datos reales: se detuvo el gate sintético.

## Qué cambió

Commit `ba09d146c0227bd0297fa1abfc6c5b6b8c301e7d`, rama `fix/SCRUM-25-messaging-recovery`:

- Esperar vuelta de los tres nodos Rabbit y Kafka ISR3 después de la pérdida de miembro. Arranque del contenedor y recuperación completa son estados distintos.
- Iniciar las tres paradas Kafka juntas para que los controladores aún participen durante el inicio del cierre. Margen Docker de 420 s frente a deadline Kafka de 300 s, timeout del cliente Docker mayor; Rabbit se apaga en orden con 120 s. Es parada total con tráfico drenado para respaldo, no mantenimiento rolling.
- Validar **todos** los estados antes de cualquier copia: detenidos/exited, exit 0/143, sin OOM ni error runtime. Exit137 continúa siendo fallo. Exigir también `.kafka_cleanshutdown` de cada miembro Kafka.
- Completar las seis copias a volúmenes nuevos/vacíos y comparar SHA-256 de cada archivo antes de recrear ningún proceso. Restaurar Rabbit último detenido primero y conservar DNS/nombre de nodo/cookie/configuración/IDs; no reformatear datos.
- Comparar clusterId/topicId, offsets confirmados y finales de las tres particiones antes/después. Comprobar clave Kafka, cuerpo e identificador Rabbit originales, consumo exclusivo del pendiente y cola/grupo vacíos después.
- Añadir negativos del guard para kill137, exit no esperado, OOM, proceso vivo, error runtime y estado dead. No deshabilitar TLS, ACL, RF3/minISR2, quorum ni apagado controlado.

## Qué pasó con la corrección

La primera ejecución corregida completó ocho pruebas reales/contratos en **278.321 s**, sin fallos ni skips. Los seis brokers cerraron Kafka=143/Rabbit=0. Se restauraron seis volúmenes nuevos con hashes coincidentes, y volvió la membresía de tres en ambos tipos de broker.

Snapshot exacto observado, antes=después:

```json
{"clusterId":"abcdefghijklmnopqrstuv","partitions":[[0,2,3],[1,0,0],[2,0,0]],"topicId":"UlkhDegHSamagOcvqS7r8g"}
```

Cada fila es `[partición, offset confirmado del grupo, fin del log]`. Tras consumir 001/002 antes de la copia, el grupo recuperado consumió solo `synthetic-command-003`; confirmó su posición y luego no recibió registros. Rabbit devolvió el mismo cuerpo y `messageId=synthetic-command-003`, luego quedó vacío. Las lecturas previas 001/002, el nack/requeue y la escritura confirmada durante caída de un miembro también pasaron. Los IDs de topic de otra ejecución pueden ser distintos: solo deben coincidir dentro del mismo backup/restore.

La suite offline separada ejecutó 68 casos: **62 pasaron, seis opt-in omitidos**, sin fallos. Incluyó los nuevos negativos de apagado y mantuvo los guards de QA parcial/EC2, propietario/TLS, planes/estado, ledger y restore. Kubeconform 0.7.0: 36 objetos Kubernetes + 6 CSI válidos, cero errores/omitidos. Todos los cinco scripts shell pasaron `bash -n`, JavaScript pasó `node --check`; Python AST/JSON válidos. Gitleaks sobre el diff de código: sin hallazgos.

La repetición final sobre el commit de corrección, con todos los casos de QA y brokers habilitados, se registra en `qa-broker-final-result.json`. Ese registro prevalece para el resultado final; el log local completo queda ignorado en `.local/qa-brokers/final-test.txt` y su checksum permite contrastarlo sin versionar material del fixture.

## Qué queda pendiente

No se ejecutaron AWS, volúmenes EBS, cifrado/custodia off-site, restauración coordinada con DB/outbox/nonce/recibos reales, red privada de QA, automatización n8n activa ni callback desplegado. La prueba usa el cliente AMQP nativo dentro de la imagen n8n fijada, pero no ejecuta aquí un workflow n8n completo. Tampoco prueba pérdida total de AZ, cuotas, latencias/capacidad ni failover de hosts de aplicaciones. No se añadieron jobs al workflow del otro agente. Esas evidencias siguen en los gates [parcial y completo](qa-promotion-package.md), y PR #17 permanece intacto.

## Reproducción

Requisitos: Docker Linux, Python, JDK 25/javac/keytool y OpenSSL; imágenes fijadas en `render.py`/`local_cluster.py`. PowerShell:

```powershell
$env:UIO_QA_BROKER_TEST='1'
python -u -m unittest discover -s infra/terraform/qa -p 'test_*.py' -v
```

La variable habilita dos pruebas broker; los cuatro opt-in adicionales (n8n empaquetado y guard PostgreSQL) requieren sus flags propios y no deben declararse ejecutados. El fixture usa puertos internos y no necesita credenciales cloud. Para repetir solo brokers: `python -u -m unittest discover -s infra/terraform/qa -p test_brokers.py -v` con la misma variable.

El render offline requiere kubeconform 0.7.0 explícito: `python infra/terraform/qa/brokers/validate_render.py --kubeconform /ruta/kubeconform`. Descargar de [release oficial](https://github.com/yannh/kubeconform/releases/tag/v0.7.0), verificar el archivo Windows amd64 SHA256 `9cb75551d81c909c2241ab383ced2be68363b5bfb15fd989badcc5a63bea5d7e` o Linux amd64 `c31518ddd122663b3f3aa874cfe8178cb0988de944f29c74a0b9260920d115d3`. No se modifica el instalador CI de dev.
