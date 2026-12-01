resource "aws_cloudwatch_log_group" "session" {
  for_each          = toset(concat(["/aws/eks/uio-qa-session/cluster"], var.qa_stage == "full" ? ["/uio/qa/automation"] : []))
  name              = each.key
  retention_in_days = 7
  kms_key_id        = var.data_key_arn
  lifecycle {
    prevent_destroy = true
  }
}
