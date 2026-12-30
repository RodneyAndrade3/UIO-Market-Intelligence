// Only the configured read-only catalog passes through this gate.
// A single trial after cooldown prevents concurrent probes during an outage.
export function catalogCircuit(now = Date.now) {
  let consecutive = 0;
  let blockedUntil = 0;
  let probing = false;
  let generation = 0;
  return async function read(operation, signal) {
    if (probing || now() < blockedUntil) {
      throw new Error('El catálogo no responde. Inténtalo en unos segundos o registra el precio a mano.');
    }
    const trial = blockedUntil !== 0;
    if (trial) probing = true;
    const ticket = generation;
    try {
      const result = await operation();
      if (ticket === generation) {
        consecutive = 0;
        blockedUntil = 0;
      }
      return result;
    } catch (error) {
      if (!signal.aborted && ticket === generation && (trial || ++consecutive >= 3)) {
        generation++;
        blockedUntil = now() + 30000;
      }
      throw error;
    } finally {
      if (trial) probing = false;
    }
  };
}
