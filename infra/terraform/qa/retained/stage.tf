variable "qa_stage" {
  description = "Stage-bound retained assets; never reuse a full state for the partial stage."
  type        = string
  default     = "full"
  validation {
    condition     = contains(["partial", "full"], var.qa_stage)
    error_message = "QA stage must be partial or full."
  }
}
resource "terraform_data" "stage" {
  input = var.qa_stage
  lifecycle {
    ignore_changes  = [input]
    prevent_destroy = true
    postcondition {
      condition     = self.output == var.qa_stage
      error_message = "Retained state belongs to another QA stage. Keep its assets protected."
    }
  }
}
output "qa_stage" { value = var.qa_stage }

variable "qa_topology" {
  type        = string
  default     = "eks"
  description = "Explicit runtime family. The two-EC2 candidate uses its own retained/runtime keys; never adopt an older state."
  validation {
    condition     = contains(["eks", "ec2"], var.qa_topology) && (var.qa_topology != "ec2" || var.qa_stage == "partial")
    error_message = "Use eks, or ec2 for the reviewed partial stage only."
  }
}
resource "terraform_data" "topology" {
  input = var.qa_topology
  lifecycle {
    ignore_changes = [input]
    postcondition {
      condition     = self.output == var.qa_topology
      error_message = "Do not rebind retained assets to a different runtime family."
    }
  }
}
output "qa_topology" { value = var.qa_topology }
