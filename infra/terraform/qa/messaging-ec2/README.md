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

El montaje por ID de los volúmenes, arranque seguro de Kafka/RabbitMQ, reglas del callback y salida de MS-02 en su capa propietaria, emisión TLS/ACL, bases/credenciales y las pruebas de recuperación y entrega de extremo a extremo forman la siguiente fase. El DNS `rabbitmq-0` se usa como destino inicial de n8n; el failover de automatización requiere una decisión y una prueba aparte. El [plan de Terraform](../../../../docs/qa-messaging-terraform-plan.md) describe la integración y la reversión.
