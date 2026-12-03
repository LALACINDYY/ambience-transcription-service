# Project conventions

- Keep deployable business defaults in `config/ambience.properties`.
- Bind new business settings through `ApplicationSettings`, validate them at startup, and inject settings through constructors. Do not scatter defaults or mutable static configuration across services.
- API, Worker and local launcher share this single editable file. Maven packages it as a resource without maintaining a second source copy. Module application.properties files contain bootstrap references only. Do not create separate local.properties or duplicate default values. Documented environment variables remain supported.
- A Java settings bean is process-local. Shared ASR concurrency must remain enforced through the database, including occupied slots from crashed workers.
- Provider assumptions approved for this exercise: cancellation stops remote ASR work, and all work associated with a reservation ends within `slot-timeout-ms` of `reserved_at` (including dispatch/network delay). Periodic DB expiry cleanup replaces process registration; do not add a Worker table, PID checks or heartbeat leases. These are explicit exercise contracts, not generic HTTP guarantees. Keep token-guarded releases and reject expired executor tasks. Capacity changes require an approved provider limit and the documented drain procedure.
- Keep dispatch admission one task at a time. Add batching only when measurements justify it and the user approves the added complexity.
- Add Javadoc to methods and constructors, documenting their purpose, parameters, return values and relevant failure behavior.
- New configurable policies must not conflict with fixed database constraints; use a new migration rather than editing an applied migration.
