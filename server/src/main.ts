import { createLogger, loadLogConfigFromEnv, ServiceLifecycle } from "@open592/logging";

import { GAME_TICK_MS, TickClock } from "./engine/tickClock.ts";

/** Boots the Open592 server process with structured lifecycle logging. */
export function startServer(): TickClock {
  const config = loadLogConfigFromEnv("server");
  const logger = createLogger(config, "lifecycle");
  const lifecycle = new ServiceLifecycle(logger, { tick_ms: GAME_TICK_MS });
  const clock = new TickClock();
  lifecycle.markStarted({ initial_tick: clock.tick });
  lifecycle.stop("bootstrap_complete");
  return clock;
}

if (import.meta.main) {
  startServer();
}
