.PHONY: build run docker-up docker-up-cloudflare docker-down docker-build docker-logs docker-rebuild clean tests test lint vet fmt fmt-check tidy access-ips storage-status

COMPOSE := ./deploy/compose.sh
CLOUDFLARE_COMPOSE := ./deploy/compose.sh --cloudflare

build:
	cargo build --release --manifest-path atlas-server/Cargo.toml

run:
	cd atlas-server && cargo run

docker-build:
	$(COMPOSE) build

docker-up:
	@token="$$CLOUDFLARE_TUNNEL_TOKEN"; \
	if [ -z "$$token" ] && [ -f .env ]; then \
		token=$$(sed -n 's/^[[:space:]]*CLOUDFLARE_TUNNEL_TOKEN=//p' .env | tail -n 1 | tr -d '\r"'); \
	fi; \
	if [ -n "$$token" ]; then \
		echo "Starting Atlas with Cloudflare named tunnel (CLOUDFLARE_TUNNEL_TOKEN set)"; \
		$(CLOUDFLARE_COMPOSE) up -d --remove-orphans; \
	else \
		echo "Starting Atlas locally (CLOUDFLARE_TUNNEL_TOKEN not set)"; \
		$(COMPOSE) up -d --remove-orphans; \
	fi

docker-up-cloudflare:
	$(CLOUDFLARE_COMPOSE) up -d --remove-orphans

docker-down:
	$(COMPOSE) down --remove-orphans

docker-logs:
	$(COMPOSE) logs -f

docker-rebuild:
	$(MAKE) docker-down
	$(MAKE) docker-build
	$(MAKE) docker-up

clean:
	cd atlas-server && cargo clean
	rm -f atlas-server/server

test:
	cd atlas-server && cargo test

tests: docker-build
	DISABLE_RATE_LIMIT=true REQUIRE_APPROVED_SESSIONS=false AUTO_APPROVE_SESSIONS=false ALLOW_REGISTRATION=true $(COMPOSE) up -d --force-recreate app
	sleep 3
	DISABLE_RATE_LIMIT=true REQUIRE_APPROVED_SESSIONS=false AUTO_APPROVE_SESSIONS=false ALLOW_REGISTRATION=true $(COMPOSE) --profile test build test
	DISABLE_RATE_LIMIT=true REQUIRE_APPROVED_SESSIONS=false AUTO_APPROVE_SESSIONS=false ALLOW_REGISTRATION=true $(COMPOSE) --profile test run --rm test

fmt:
	cd atlas-server && cargo fmt

fmt-check:
	cd atlas-server && cargo fmt --check

vet:
	cd atlas-server && cargo clippy --all-targets -- -D warnings

lint:
	cd atlas-server && cargo fmt --check
	cd atlas-server && cargo clippy --all-targets -- -D warnings

tidy:
	cd atlas-server && cargo fetch

access-ips:
	$(COMPOSE) exec app sh -c 'true' >/dev/null 2>&1 || true
	@echo "Use: curl -H \"Authorization: Bearer <admin_token>\" http://127.0.0.1:8080/admin/access"

storage-status:
	$(COMPOSE) --status
