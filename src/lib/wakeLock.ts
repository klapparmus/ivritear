export class ScreenWakeLockController {
  private sentinel: WakeLockSentinel | null = null;
  private wanted = false;
  private visibilityListener: (() => void) | null = null;

  public async acquire(): Promise<boolean> {
    this.wanted = true;
    this.attachVisibilityListener();
    return this.requestInternal();
  }

  public async release(): Promise<void> {
    this.wanted = false;
    this.detachVisibilityListener();
    if (this.sentinel) {
      try {
        await this.sentinel.release();
      } catch {
        // Ignore already-released wake lock
      }
      this.sentinel = null;
    }
  }

  private async requestInternal(): Promise<boolean> {
    const wakeLockApi = typeof navigator !== "undefined" ? navigator.wakeLock : undefined;
    if (!wakeLockApi?.request) return false;
    if (this.sentinel && !this.sentinel.released) return true;

    try {
      const lock = await wakeLockApi.request("screen");
      this.sentinel = lock;
      lock.addEventListener("release", () => {
        if (this.sentinel === lock) {
          this.sentinel = null;
        }
      });
      return true;
    } catch {
      return false;
    }
  }

  private attachVisibilityListener(): void {
    if (this.visibilityListener) return;
    this.visibilityListener = () => {
      if (this.wanted && document.visibilityState === "visible") {
        void this.requestInternal();
      }
    };
    document.addEventListener("visibilitychange", this.visibilityListener);
  }

  private detachVisibilityListener(): void {
    if (!this.visibilityListener) return;
    document.removeEventListener("visibilitychange", this.visibilityListener);
    this.visibilityListener = null;
  }
}
