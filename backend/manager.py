"""Barcha ulangan foydalanuvchilarning forwarder'larini boshqaradi:
server qayta ishga tushganda mavjud sessiyalarni tiklaydi, yangi
ulanishlarni ishga tushiradi/to'xtatadi.
"""

import asyncio
import logging
from typing import Dict

import config
import session_store
from forwarder import UserForwarder

log = logging.getLogger("manager")


class SessionManager:
    def __init__(self) -> None:
        self._forwarders: Dict[str, UserForwarder] = {}
        # BUG FIX: bitta user_key uchun start_forwarder/stop_forwarder
        # bir-biriga qo'shilib ketmasligi uchun (masalan ikkita parallel
        # QR-login finalize chaqiruvi) - har bir user_key o'zining
        # navbatiga ega bo'ladi.
        self._locks: Dict[str, asyncio.Lock] = {}

    async def restore_all(self) -> None:
        # ESKATMA: bu yerda MEDIA_BACKUP_DISABLED tekshirilmaydi - u faqat
        # eski, xavfsiz bo'lmagan /sessions/register endpointiga tegishli.
        # Endi saqlanadigan barcha sessiyalar xavfsiz QR-login oqimi orqali
        # olinadi (qr_login.py), shuning uchun tiklash xavfsiz.
        for user_key in session_store.list_user_keys():
            session_string, target_chat_id = session_store.get_session(user_key)
            if session_string:
                try:
                    await self.start_forwarder(user_key, session_string, target_chat_id)
                except Exception:
                    log.exception("failed to restore session for %s", user_key)

    def _lock_for(self, user_key: str) -> asyncio.Lock:
        lock = self._locks.get(user_key)
        if lock is None:
            lock = asyncio.Lock()
            self._locks[user_key] = lock
        return lock

    async def start_forwarder(self, user_key: str, session_string: str, target_chat_id) -> None:
        # BUG FIX: ilgari shu yerda tekshirish-va-yozish orasida lock yo'q
        # edi - bir xil user_key uchun ikkita parallel chaqiruv (masalan
        # qr_login.py'ning fire-and-forget _finalize_forwarder'i yangi
        # QR-login urinishi bilan poyga qilsa) ikkalasi ham "existing"ni
        # bo'sh ko'rib, IKKITA jonli UserForwarder yaratib qo'yardi - biri
        # abadiy osilib qolardi (ulanish oqib ketadi, xabarlar ikki marta
        # forward bo'lishi mumkin edi).
        async with self._lock_for(user_key):
            existing = self._forwarders.get(user_key)
            if existing:
                await existing.stop()
            fw = UserForwarder(user_key, session_string, target_chat_id)
            await fw.start()
            self._forwarders[user_key] = fw

    async def stop_forwarder(self, user_key: str) -> None:
        async with self._lock_for(user_key):
            fw = self._forwarders.pop(user_key, None)
            if fw:
                await fw.stop()

    def set_target(self, user_key: str, target_chat_id: int) -> None:
        session_store.set_target(user_key, target_chat_id)
        fw = self._forwarders.get(user_key)
        if fw:
            fw.set_target(target_chat_id)

    def is_connected(self, user_key: str) -> bool:
        return user_key in self._forwarders
