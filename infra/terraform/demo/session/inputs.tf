variable "session_open" {
  description = "Create the four temporary instances and NAT. Review the closing plan before changing this value."
  type        = bool
  default     = false
}

variable "host_ami" {
  description = "Reviewed official Amazon ECS-optimized AL2023 x86_64 AMI for us-east-1."
  type        = string
  default     = null
  validation {
    condition     = var.host_ami == null || can(regex("^ami-[0-9a-f]{17}$", var.host_ami))
    error_message = "Set the pinned 17-hex-digit Amazon AMI ID."
  }
}

variable "instance_profiles" {
  description = "Preapproved scoped SSM profiles provisioned outside this root, one per owner."
  type        = map(string)
  default     = {}
}

variable "allow_shared_academy_profile" {
  description = "Select the LabInstanceProfile/LabRole approval for synthetic data in the account ending in 4309."
  type        = bool
  default     = false
}

variable "postgres_version" {
  description = "Pinned orderable PostgreSQL 17 minor version, verified in the second account."
  type        = string
  default     = "17.7"
  validation {
    condition     = can(regex("^17\\.[0-9]+$", var.postgres_version))
    error_message = "Select a specific available minor version of PostgreSQL 17."
  }
}

variable "release" {
  description = "Approved ECR manifest digests and Secrets Manager version IDs. Omit for DB provisioning and seeding."
  type = map(object({
    image_digest   = string
    bundle_version = string
  }))
  default = {}
  validation {
    condition = alltrue([
      for owner in values(var.release) :
      can(regex("^sha256:[0-9a-f]{64}$", owner.image_digest)) &&
      can(regex("^[a-zA-Z0-9-]{32,64}$", owner.bundle_version))
    ])
    error_message = "Each release needs a registry manifest digest and a Secrets Manager version ID."
  }
}

variable "enable_web_preview" {
  description = "Enable a static CloudFront preview using the private main bucket."
  type        = bool
  default     = false
}
