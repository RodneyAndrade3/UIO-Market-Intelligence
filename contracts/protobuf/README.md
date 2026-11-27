# Internal gRPC contracts

Future schemas use owner namespaces and explicit versions (for example
`uio/studies/v1/`). Add business protobuf definitions and code generation with
the contract task. Authenticate callers and forward identity context; database
ownership and local authorization remain with the service. No RPC is active yet.
