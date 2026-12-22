import { test } from 'node:test';
import { scenario } from './scenario-support.mjs';
import { registerScenarios } from './scenario-cases.mjs';
registerScenarios(test, scenario);
