# Bundled model pricing snapshot

`model_prices_and_context_window.json` is copied from
[`Wei-Shaw/model-price-repo`](https://github.com/Wei-Shaw/model-price-repo) and is used as the
offline startup snapshot of vendor list prices (USD per token) from that community-maintained catalog. The
catalog is not published by the vendors and does not guarantee that a price is current.

- SHA-256 of `model_prices_and_context_window.json` as shipped here: `297cebd199d6c8d27e8dddda9341a6940857d30975ac4980bf47dae7f8bc234e`
- Source commit: `7a8d0c02`
- Source timestamp: `2026-12-28T23:15:54Z`
- License: MIT, as stated by the upstream repository (credited in the top-level `NOTICE`). Its copyright notice and
  license text still have to be fetched from the upstream repository and added here as `LICENSE`.

At runtime the service periodically downloads the current JSON and checksum from the same
repository. A failed download or checksum validation leaves the last verified catalog active.
