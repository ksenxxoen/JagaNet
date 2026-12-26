# Regional overlay

Production supplies region-specific lists outside git. The repository stays
region-neutral: unset variables and missing files disable the matching feature.

## Block lists

| Variable | Default | Meaning |
|---|---|---|
| `BLOCKLIST_PRIMARY_URL` | empty | URL of a newline-separated CIDR/IP list. Empty = off. |
| `BLOCKLIST_SECONDARY_URL` | empty | URL of a CSV `provider,cidr,region`. Empty = off. |
| `BLOCKLIST_SUBNET_WARN_PREFIX` | `32` | IPv4 prefixes shorter than this are a warning, not an alarm. |

Example:

```
BLOCKLIST_PRIMARY_URL=https://lists.example.com/primary.lst
BLOCKLIST_SECONDARY_URL=https://lists.example.com/providers.csv
```

## Regional direct routing

| Variable | Default | Meaning |
|---|---|---|
| `VLESS_SUB_REGIONAL_DIRECT` | off | `1`/`on` turns the feature on. |
| `REGIONAL_ROUTING_FILE` | unset | Path to the JSON profile below. Missing or unset = no-op. |
| `VLESS_SUB_REGIONAL_DIRECT_EXTRA` | empty | Extra direct domain suffixes. |
| `VLESS_SUB_REGIONAL_PROXY_EXTRA` | empty | Extra suffixes forced through the tunnel. |

JSON format (`example.com` only):

```json
{
  "geoip": "zz",
  "tlds": ["example"],
  "direct": ["shop.example.com", "ipify.org"],
  "proxied": ["wiki.example.org"]
}
```

- `geoip`: optional two-letter code or `geoip:zz`.
- `tlds`: optional zone list.
- `direct` / `proxied`: domain suffixes.

## Desktop split-tunnel CIDR file

The client embeds `desktop/vpn/split/home_ipv4.txt`. Git holds a comment-only
placeholder so builds and `go test` succeed without a private overlay.

At build time, copy the real list over that file (or generate it):

```
go run scripts/genhome.go -cc ZZ -out vpn/split/home_ipv4.txt
```

The UI label is «Локальные сайты» / local sites. The populated file is not committed.

## Legal documents

| Variable | Default | Meaning |
|---|---|---|
| `LEGAL_DOCS_DIR` | unset | Directory of `boopvpn-terms.pdf`, `boopvpn-privacy.pdf` and optional `.docx` files, served at `/docs/…`. Unset or missing files: 404. |

`/terms` and `/privacy` still redirect to those PDF paths.

## Currency

| Variable | Default | Meaning |
|---|---|---|
| `CURRENCY_RU` | `RUB` | Currency shown for the Russian interface language. |
| `CURRENCY_DE` | `EUR` | Currency shown for German. |
| `CURRENCY_EN` | `EUR` | Currency shown for English. |
| `PRICE_RUB_*` / `PRICE_EUR_*` | existing defaults | First-start tariff prices in minor units. After that, tariffs live in the database. |
