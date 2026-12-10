import { defaultSystemConfig } from "./shared/defaults/settings.ts";
import { readFileSync } from "node:fs";
console.log(JSON.stringify(defaultSystemConfig, null, 2));
