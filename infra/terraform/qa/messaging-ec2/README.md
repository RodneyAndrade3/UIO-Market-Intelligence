# QA: infraestructura de mensajería EC2

Este root prepara la capacidad de Kafka, RabbitMQ y n8n con un estado separado en `qa/ec2/messaging/terraform.tfstate`. El root `runtime-ec2` sigue a cargo de MS-01, MS-02, sus RDS, ALB y red. Aquí se leen las referencias de esa capa, sin importarlas ni gestionar sus recursos. El proveedor está fijado a AWS 6.40.0.

## Alcance

- Tres hosts privados (un par Kafka/RabbitMQ por AZ), seis discos de datos gp3 cifrados con protección contra borrado y una tercera subnet privada asociada a la ruta existente. Las EC2 requieren la AMI revisada y el perfil Academy existente. Se aprovisionan los hosts y adjuntan los discos; todavía no se formatean ni se arranca ningún broker.
- DNS privado `messaging.qa.internal`. La imagen aprobada de n8n solo acepta nombres de RabbitMQ bajo `.qa.internal`. Se mantiene intacta la zona de los servicios `uio-qa.internal`, que sigue siendo el destino HTTPS del callback.
- RDS PostgreSQL privada y cifrada para automatización, con TLS obligatorio, backups, contraseña maestra gestionada por RDS y protección contra borrado. Los roles y bases de n8n y del adaptador se inicializan por separado en una fase posterior.
- Con `automation = null` solo se crea la infraestructura base. Con imágenes por digest, roles revisados y JSON secret refs versionadas, se registra la tarea Fargate privada y el servicio con `desired_count = 0`. El operador verifica de antemano los repositorios ECR y los permisos de ejecución. Los valores de los secretos se guardan fuera de Terraform.

## Verificación local

Desde este directorio, usar únicamente el backend deshabilitado. Las pruebas HCL emplean `mock_provider "aws"` y todos sus runs son de tipo `plan`.

```sh
terraform fmt -check -recursive
terraform init -backend=false -input=false -lockfile=readonly
terraform validate
terraform test
```

## Antes de generar el plan real

Usar las referencias aceptadas de `runtime-ec2.future_messaging_attachment` para `attachment`; `studies_security_group` corresponde a `service_security_group_ids.studies`. Verificar la cuenta, VPC y zona, CIDR libre y tercera AZ, coincidencia de las rutas privadas, AMI sin servicios preactivados, permisos Academy, ECR/KMS/SSM, cuotas y costes. Configurar el backend S3 existente con su llave KMS y el prefijo separado. Guardar inputs y salidas del plan de forma privada. El primer plan solo puede añadir recursos de mensajería o leer las referencias existentes.

Las reglas del callback y de salida de MS-02, la emisión TLS/ACL, las bases y credenciales, y la prueba de entrega de extremo a extremo se completan antes de activar la integración. El DNS `rabbitmq-0` es el destino inicial de n8n. Su conmutación por error requiere una prueba aparte. El [plan de Terraform](../../../../docs/qa-messaging-terraform-plan.md) describe la integración y la reversión.

## Montaje y arranque explícitos de Kafka y RabbitMQ

`../brokers/ec2_host.py` se ejecuta como root desde una instalación administrada por root del código revisado. El launcher usa los DNS privados y los ID de volumen de la salida `broker_hosts`. Cada host tiene dos manifiestos JSON protegidos por root, uno por miembro. Ejemplo con valores sintéticos:

```json
{
  "member": "kafka-0",
  "volume_id": "vol-0123456789abcdef0",
  "filesystem_uuid": "01234567-89ab-cdef-0123-456789abcdef",
  "filesystem": "ext4",
  "private_ip": "10.42.128.8",
  "cluster_id": "abcdefghijklmnopqrstuv"
}
```

- Preparar cada volumen dedicado con ext4 o XFS y verificarlo antes de ponerlo en servicio. Para restaurar, usar el volumen recuperado y verificar su origen antes de actualizar el ID EBS del manifiesto y de la marca. El launcher no formatea discos ni modifica la marca. El `cluster_id` de Kafka se conserva en los tres miembros. RabbitMQ usa `null` y debe restaurarse con el mismo nombre Erlang y cookie.
- En la raíz del volumen, con propietario root, preparar `.uio-broker.json` con `member`, `volume_id`, `filesystem_uuid` y `cluster_id` iguales a los del manifiesto. El subdirectorio `data/` aloja los datos y pertenece a `1000:1000` para Kafka o `100:101` para RabbitMQ. La marca y los directorios deben impedir escritura a grupo y otros. Para una recuperación, conservar la identidad de los datos originales. El cambio de nombres desde un clúster EKS de RabbitMQ queda fuera de esta restauración.
- Preparar `/run/uio-messaging/<member>/private` sobre tmpfs, con directorio `0750` y archivos `0440`, todos de root con el grupo numérico del broker. Usar solo los nombres de archivos de `KAFKA_FILES` o `RABBIT_FILES` en `../brokers/render.py`. Emitir certificados para los DNS de EC2 y conservar la cookie Erlang al recuperar RabbitMQ.
- Cargar en Docker las imágenes revisadas por digest. La primera regla de `FORWARD` debe saltar a `DOCKER-USER`, y la primera regla de esa cadena debe bloquear `169.254.169.254/32` con `DROP` o `REJECT`. Los puertos de cliente y réplica se publican en la IPv4 privada del manifiesto, con acceso limitado por los security groups del módulo.

```sh
sudo python3 ../brokers/ec2_host.py mount /etc/uio-messaging/kafka-0.json
sudo python3 ../brokers/ec2_host.py start /etc/uio-messaging/kafka-0.json
```

El comando `mount` verifica el serial NVMe, UUID, opciones de montaje y marca. `start` repite esas verificaciones antes de crear el contenedor y usa únicamente el directorio `data/` del volumen montado. Realizar estas operaciones sin cambios simultáneos de adjuntos o montajes. Verificar la salud de los tres miembros de cada broker y ejecutar `/etc/uio/bootstrap.sh` desde los contenedores del miembro 0 para aplicar y verificar ACL y colas. Antes de respaldar o desmontar, detener los contenedores y comprobar la salida limpia. Tras reiniciar el host, volver a preparar el material privado y ejecutar el launcher. Quitar el contenedor detenido antes de volver a ejecutar `start`, conservando el volumen, y retirar su directorio temporal de configuración si sigue presente.

Desde la raíz del repositorio, ejecutar la prueba local con Docker, OpenSSL y JDK:

```sh
UIO_QA_BROKER_TEST=1 python3 -m unittest discover -s infra/terraform/qa -p test_brokers.py -v
```

Las pruebas del host simulan el inventario NVMe y la tabla de montajes. El ensayo Docker usa volúmenes locales con datos sintéticos, los DNS de EC2, las mismas imágenes, la configuración TLS y los comandos de arranque de ambos brokers. Verifica pérdida de un miembro y recuperación en frío de mensajes, offsets e identificadores.
