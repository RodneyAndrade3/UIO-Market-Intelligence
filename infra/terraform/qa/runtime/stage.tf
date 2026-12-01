variable "qa_stage" {
  description = "Explicit QA stage. Partial runs only the two application services; full retains all messaging requirements. Never switch an existing state between stages."
  type        = string
  default     = "full"
  validation {
    condition     = contains(["partial", "full"], var.qa_stage)
    error_message = "QA stage must be partial or full."
  }
}

# A bound state's stage cannot be changed by updating an input variable.
resource "terraform_data" "stage" {
  input = var.qa_stage
  lifecycle {
    ignore_changes = [input]
    postcondition {
      condition     = self.output == var.qa_stage
      error_message = "This state is bound to another QA stage. Do not migrate, destroy or adopt its resources to change stages."
    }
  }
}
output "qa_stage" { value = var.qa_stage }
