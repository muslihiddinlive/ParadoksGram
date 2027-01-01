"""Barcha ulangan foydalanuvchilarning forwarder'larini boshqaradi:
server qayta ishga tushganda mavjud sessiyalarni tiklaydi, yangi
ulanishlarni ishga tushiradi/to'xtatadi.
"""

import asyncio
import logging
from typing import Dict

import copy_store
import edit_store
import session_store
from forwarder import UserForwarder

log = logging.getLogger("manager")


class SessionManager:
    def __init__(self) -> None:
        self._forwarders: Dict[str, UserForwarder] = {}
        # Bitta user_key bo'yicha amallar navbat bilan bajariladi.
        self._locks: Dict[str, asyncio.Lock] = {}

    def _lock_for(self, user_key: str) -> asyncio.Lock:
        lock = self._locks.get(user_key)
        if lock is None:
            lock = asyncio.Lock()
            self._locks[user_key] = lock
        return lock

    async def restore_all(self) -> None:
        """Darhol qaytadi - har bir forwarder fonda ulanadi va uzilsa o'zi
        qayta urinadi."""
        for user_key in session_store.list_user_keys():
            try:
                entry = session_store.get_entry(user_key)
                if entry is None:
                    continue
                if not entry["token_hash"] or not entry["target_chat_id"]:
                    # Eski format: egasi tasdiqlanmagan yozuv ishga
                    # tushirilmaydi. Egasi qayta ulanganda almashtiriladi.
                    log.warning("%s: eski yozuv, qayta ulanish kerak", user_key)
                    continue
                fw = UserForwarder(user_key, entry["session"], int(entry["target_chat_id"]))
                fw.start_in_background()
                self._forwarders[user_key] = fw
            except Exception:
                log.exception("failed to restore session for %s", user_key)

    async def activate(
        self,
        user_key: str,
        session_string: str,
        target_chat_id: int,
        token_hash: str,
        client=None,
    ) -> None:
        """Yangi tasdiqlangan seansni ishga tushiradi. Muvaffaqiyatsiz
        bo'lsa yangi seans bekor qilinadi, eskisi o'z holida qoladi."""
        async with self._lock_for(user_key):
            fw = UserForwarder(user_key, session_string, target_chat_id, client=client)
            try:
                await fw.start()
                await fw.announce()
                previous = session_store.get_entry(user_key)
                session_store.save_session(user_key, session_string, target_chat_id, token_hash)
            except BaseException:
                await fw.stop(revoke=True)
                raise
            old = self._forwarders.get(user_key)
            self._forwarders[user_key] = fw
            # Eski seans "Qurilmalar"da osilib qolmasin.
            if old is not None:
                await old.stop(revoke=True)
            elif previous is not None:
                await self._revoke_session(user_key, previous["session"])

    async def _revoke_session(self, user_key: str, session_string: str) -> bool:
        try:
            fw = UserForwarder(user_key, session_string, 0)
            return await fw.stop(revoke=True)
        except Exception:
            log.exception("failed to revoke stored session for %s", user_key)
            return False

    async def disconnect(self, user_key: str) -> bool:
        """Seansni bekor qiladi va foydalanuvchi ma'lumotlarini o'chiradi.
        Telegram'da bekor qilinganiga ishonch bo'lsa True."""
        async with self._lock_for(user_key):
            return await self._disconnect_locked(user_key)

    async def disconnect_if_token(self, user_key: str, token_hash: str) -> None:
        """Faqat o'sha ulanish hali amalda bo'lsa uzadi."""
        async with self._lock_for(user_key):
            entry = session_store.get_entry(user_key)
            if entry is not None and entry["token_hash"] == token_hash:
                await self._disconnect_locked(user_key)

    async def _disconnect_locked(self, user_key: str) -> bool:
        fw = self._forwarders.pop(user_key, None)
        if fw is not None:
            revoked = await fw.stop(revoke=True)
        else:
            entry = session_store.get_entry(user_key)
            revoked = entry is not None and await self._revoke_session(user_key, entry["session"])
        session_store.delete_session(user_key)
        copy_store.delete_user(user_key)
        edit_store.delete_user(user_key)
        return revoked

    async def set_target(self, user_key: str, target_chat_id: int) -> None:
        async with self._lock_for(user_key):
            fw = self._forwarders.get(user_key)
            if fw is None or fw.state == "revoked":
                raise KeyError(user_key)
            await fw.change_target(target_chat_id)
            session_store.set_target(user_key, target_chat_id)

    def status(self, user_key: str) -> dict:
        fw = self._forwarders.get(user_key)
        if fw is None:
            return {"connected": False, "state": "disconnected"}
        return {
            "connected": fw.state == "connected",
            "state": fw.state,
            "error": fw.last_error,
            "dropped": fw.dropped,
            "target_chat_id": fw.target_chat_id,
        }

    async def shutdown(self) -> None:
        """Server to'xtayotganda: seanslarni bekor QILMASDAN uzamiz."""
        for fw in list(self._forwarders.values()):
            await fw.stop()
        self._forwarders.clear()
