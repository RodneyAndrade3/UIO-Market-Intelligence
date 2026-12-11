mock_provider "aws" {}

variables {
  expected_account_id = "123456789012"
}

run "isolated_backend" {
  command = plan

  assert {
    condition     = output.backend_config.bucket == "uio-demo-123456789012-tfstate" && output.backend_config.allowed_account_ids[0] == "123456789012"
    error_message = "The backend must use the independent demo bucket and account guard."
  }
}

run "qa_is_rejected" {
  command = plan
  variables { expected_account_id = "123456784171" }
  expect_failures = [var.expected_account_id]
}
