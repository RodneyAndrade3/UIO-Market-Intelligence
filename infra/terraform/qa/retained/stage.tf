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
