import asyncio
import logging
import signal

from aiohttp import web

import config
from manager import SessionManager
from web import build_app

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")


async def main() -> None:
    manager = SessionManager()
    await manager.restore_all()

    app = build_app(manager)
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "0.0.0.0", config.PORT)
    await site.start()
    logging.info("listening on port %s", config.PORT)

    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGTERM, signal.SIGINT):
        try:
            loop.add_signal_handler(sig, stop.set)
        except NotImplementedError:  # Windows
            pass
    await stop.wait()
    await runner.cleanup()
    await manager.shutdown()


if __name__ == "__main__":
    asyncio.run(main())
