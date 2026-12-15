# Light

## Overview

This intermediate package groups ray tracing light systems. Direct source files are located in the nested dynamic-light and ReSTIR reservoir subpackages.

## Subdirectories & Boundaries

- [dynamic](./dynamic/README.md): Per-frame dynamic light collection, rules, accumulation, 32-byte std430 packing, and ring-buffered GPU storage upload.
- [restir](./restir/README.md): Ping-pong per-pixel ReSTIR DI reservoirs, half/full-resolution ReSTIR GI bounce reservoirs, and quality/config mapping.
