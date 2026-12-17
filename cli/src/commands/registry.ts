import { type Command } from '../lib/command';
import { build } from './build';
import { dev } from './dev';
import { hook } from './hook';
import { init } from './init';
import { installRuntime } from './install-runtime';
import { preflight } from './preflight';

/** Every command, in help order. A command ticket edits only its own file, not this list. */
export const COMMANDS: readonly Command<any>[] = [init, dev, build, installRuntime, preflight, hook];
