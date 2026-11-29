// Entry point of the published `takx-reactive` binary. Commands are registered in
// src/commands/registry.ts; this file doesn't change when one is added or filled in.
import { main } from './main';

main(process.argv.slice(2)).then(
  (code) => {
    process.exitCode = code;
  },
  (e: unknown) => {
    process.stderr.write(`takx-reactive: ${(e as Error)?.stack ?? String(e)}\n`);
    process.exitCode = 1;
  },
);
