# ActivaciÃ³n de n8n en QA

## Estado de partida

MS-02 entregÃ³ el evento original a Kafka y encolÃ³ su comando en RabbitMQ. Antes de activar n8n, volver a comprobar que ese comando estÃ© listo, con cero consumidores y la cola de errores vacÃ­a. Guardar esa captura privada como `before.json`. Mantener el ingreso de estudios en pausa durante el ensayo para que las mediciones correspondan al comando original.

## Infraestructura y arranque

1. Aplicar el plan revisado de dependencias tras la autorizaciÃ³n. Prepara dos repositorios ECR inmutables, tres secretos vacÃ­os, logs, una RDS privada Multi-AZ y las reglas privadas entre automatizaciÃ³n, RabbitMQ, su RDS y el listener HTTPS de MS-01. El servicio de n8n todavÃ­a tiene cero tareas. Terraform conserva las EC2, los brokers y las bases de los dos microservicios.
2. Publicar las dos imÃ¡genes y registrar sus digests de ECR. En la RDS nueva, crear `n8n_db` y `automation_db` con sus dos roles propietarios distintos. Usar el administrador de RDS solo durante la inicializaciÃ³n desde la red de automatizaciÃ³n. Revocar `CONNECT` de `PUBLIC` y comprobar que cada rol puede abrir solo su propia base con TLS verificado. Completar la URL del adaptador con el endpoint real y `sslmode=verify-full`.
3. Publicar las versiones inmutables de los tres secretos preparados y la versiÃ³n reservada del bundle de MS-01. Esa versiÃ³n habilita la ruta privada con la misma clave HMAC del adaptador. El plan de MS-01 actualiza Ãºnicamente su documento y asociaciÃ³n SSM sobre la EC2 existente. Antes de arrancar el consumidor, comprobar la salud de MS-01 y que la ruta privada devuelve 401 a una peticiÃ³n con firma deliberadamente invÃ¡lida. Guardar ese cÃ³digo como evidencia.
4. Confirmar que el operador puede pasar `LabRole` a ECS. En Academy, `LabRole` se usa para ejecuciÃ³n de ECS y queda fuera de los contenedores. Registrar el release con los digests y versiones de secretos reales y `automation_desired_count=0`. Preparar el workflow mediante una tarea puntual con el argumento `prepare-workflow` de n8n. Verificar salida 0 y que el comando original sigue en la cola. El argumento importa y publica el workflow sin iniciar el servidor que consume RabbitMQ.
5. Revisar un plan que cambie exclusivamente `automation_desired_count` de 0 a 1. Arrancar el consumidor solo tras aprobar el paso de activaciÃ³n. Ante un fallo, volver a cero y conservar la cola, las bases, los recibos y los callbacks para diagnÃ³stico.

## Promoción del código a QA

El workflow de la rama `qa` actualiza las dos imágenes de aplicación probadas en CI en las EC2 existentes. El estado de mensajería y ECS se administra por separado. La publicación automática conserva los lanzadores habilitados y las versiones de los bundles de los propietarios.

Antes de integrar la promoción a `qa`, comprobar que el entorno `qa` de GitHub apunta a la cuenta de Academy donde se verificó el flujo, que su sesión temporal está vigente y que el manifiesto privado `accepted-runtime.json` refleja los lanzadores y las versiones de secretos ya aplicados. Para el entorno con mensajería activa, ese manifiesto conserva `enable_studies_broker_delivery`, el grupo privado de brokers y `enable_qa_notification_callback`. Cambiar de cuenta de Academy implica revisar también las referencias de estado y del manifiesto del entorno.

Vincular la ejecución de GitHub a sus dos nuevos digests y verificar que los mismos hosts conserven su estado saludable. Usar el verificador de QA para comprobar el consumidor y el resultado ya persistido con lecturas. Una promoción del código no requiere volver a publicar el comando original.

## Evidencia del primer comando

- Usar el lector de PostgreSQL de MS-02 y de mÃ©tricas de los brokers para guardar `after.json`. Incluir `invalid_signature_http_status` obtenido antes de activar el consumidor. No leer ni reenviar el cuerpo desde RabbitMQ.
- Consultar la base `automation_db` en modo lectura, con el comando identificado en `before.json`. Generar la consulta con `python infra/terraform/qa/verify_n8n_delivery.py adapter-sql <command-id>` y guardar su Ãºnico JSON en `adapter.json`.
- Ejecutar `python infra/terraform/qa/verify_n8n_delivery.py verify before.json after.json adapter.json`. La prueba exige que Kafka conserve exactamente sus offsets, que RabbitMQ presente cero mensajes listos o sin confirmar con un consumidor y la cola de errores vacÃ­a, que exista una ejecuciÃ³n y una notificaciÃ³n, que el callback vÃ¡lido retorne 200 al primer intento y que MS-02 registre un solo resultado con el mismo comando, evento e identificador de notificaciÃ³n. Exige tambiÃ©n el 401 de la firma invÃ¡lida. Repetir la captura para confirmar los contadores.
