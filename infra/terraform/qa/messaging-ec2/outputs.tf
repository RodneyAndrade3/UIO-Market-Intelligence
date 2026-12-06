output "broker_hosts" {
  value = {
    for member, host in aws_instance.broker : member => {
      instance_id = host.id
      kafka       = aws_route53_record.broker["kafka-${member}"].fqdn
      rabbitmq    = aws_route53_record.broker["rabbitmq-${member}"].fqdn
      volumes     = { for broker in ["kafka", "rabbitmq"] : broker => aws_ebs_volume.broker["${broker}-${member}"].id }
    }
  }
}

output "automation_database_address" {
  value = aws_db_instance.automation.address
}

output "future_application_attachment" {
  description = "References for a separately authorized runtime-ec2 change. No application security-group rules are modified here."
  value = {
    broker_security_group_id     = aws_security_group.messaging["brokers"].id
    automation_security_group_id = aws_security_group.messaging["automation"].id
    kafka_bootstrap_addresses    = [for key in sort(keys(local.member_subnets)) : "${aws_route53_record.broker["kafka-${key}"].fqdn}:9093"]
    rabbitmq_addresses           = [for key in sort(keys(local.member_subnets)) : "${aws_route53_record.broker["rabbitmq-${key}"].fqdn}:5671"]
  }
}
