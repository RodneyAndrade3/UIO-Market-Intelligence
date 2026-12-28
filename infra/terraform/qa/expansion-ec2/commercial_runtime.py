"""Private peer configuration for MS-04, MS-05 and MS-06."""

COMMERCIAL_OWNERS = {"products-prices", "suppliers-quotes"}


def commercial_command(base_command, require):
    def launch(config, folder, *image):
        owner = config["owner"]
        prefix = owner + "."
        hostname = config["hostname"]
        domain = hostname[len(prefix):]
        require(hostname.startswith(prefix) and domain.endswith(".internal"))
        require(config["studies"] == "studies." + domain
                    and config["geography"] == "geography-competition." + domain)
        args = base_command(config, folder, *image)
        if owner == "sources-evidence":
            routes = {"PRICES_GRPC": "products-prices", "SUPPLIERS_GRPC": "suppliers-quotes"}
        elif owner in COMMERCIAL_OWNERS:
            prices = owner == "products-prices"
            db = "prices" if prices else "suppliers"
            require(config["identity"] == ("spiffe://uio/ms-05" if prices else "spiffe://uio/ms-06")
                    and config["db_name"] == db + "_db"
                    and config["db_user"] == "uio_" + db + "_app")
            routes = {"STUDIES_GRPC": "studies", "EVIDENCE_GRPC": "sources-evidence"}
            if prices:
                routes["GEOGRAPHY_GRPC"] = "geography-competition"
            # The original QA launcher adds Geography to every non-MS03
            # image and Studies to every image. Rebuild only the gRPC flags.
            for name, target in (("GEOGRAPHY_GRPC_HOST", config["geography"]),
                                 ("STUDIES_GRPC_HOST", config["studies"])):
                index = args.index(name + "=" + target)
                require(args[index - 1] == "--env")
                del args[index - 1:index + 1]
        else:
            return args
        for key, service in routes.items():
            args[-1:-1] = ["--env", key + "_HOST=" + service + "." + domain, "--env", key + "_PORT=9091"]
        return args
    return launch
