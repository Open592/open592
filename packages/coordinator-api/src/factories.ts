import { attachCoordinatorRpcSession } from "./capnwebServer.ts";
import type { CoordinatorServiceHandler } from "./contracts.ts";
import { createInProcessTransportPair } from "./inProcessTransport.ts";
import type { InProcessTransportControls } from "./inProcessTransport.ts";
import { ManagedCoordinatorClient } from "./managedClient.ts";
import type { ManagedCoordinatorClientOptions } from "./managedClient.ts";
import { connectWsRpcTransport } from "./wsTransport.ts";
import type { ConnectWsRpcOptions } from "./wsTransport.ts";

/** Handle returned when constructing an in-process Cap'n Web Coordinator client for dev or tests. */
export interface InProcessCoordinatorConnection {
  /** Supervised {@link CoordinatorClient} communicating via full Cap'n Web JSON serialization. */
  readonly client: ManagedCoordinatorClient;
  /** Returns fault-injection controls for the most recently established in-process transport. */
  getCurrentControls(): InProcessTransportControls | undefined;
}

/** Creates an in-process Cap'n Web client wired directly to {@code handler} with identical serialization. */
export function createInProcessCoordinatorClient(
  handler: CoordinatorServiceHandler,
  options?: Omit<ManagedCoordinatorClientOptions, "createTransport">,
): InProcessCoordinatorConnection {
  let latestControls: InProcessTransportControls | undefined;
  const client = new ManagedCoordinatorClient({
    ...options,
    createTransport: () => {
      const pair = createInProcessTransportPair();
      latestControls = pair.controls;
      attachCoordinatorRpcSession(pair.server, handler);
      return Promise.resolve(pair.client);
    },
  });
  return {
    client,
    getCurrentControls(): InProcessTransportControls | undefined {
      return latestControls;
    },
  };
}

/** Creates a networked WebSocket Cap'n Web {@link ManagedCoordinatorClient} targeting a Coordinator server. */
export function createWebSocketCoordinatorClient(
  wsOptions: ConnectWsRpcOptions,
  clientOptions?: Omit<ManagedCoordinatorClientOptions, "createTransport">,
): ManagedCoordinatorClient {
  return new ManagedCoordinatorClient({
    ...clientOptions,
    createTransport: () => connectWsRpcTransport(wsOptions),
  });
}
