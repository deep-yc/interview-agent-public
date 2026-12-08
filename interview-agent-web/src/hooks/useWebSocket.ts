import { useEffect, useRef } from 'react'
import { fetchWsTicket } from '../api/auth'
import { WSClient } from '../api/ws'
import { useChatStore } from '../store/chatStore'
import { useAuthStore } from '../store/authStore'

export function useWebSocket() {
  const clientRef = useRef<WSClient | null>(null)
  const handleServerMessage = useChatStore((s) => s.handleServerMessage)
  const setConnected = useChatStore((s) => s.setConnected)
  const token = useAuthStore((s) => s.token)

  useEffect(() => {
    if (!token) {
      clientRef.current?.disconnect()
      clientRef.current = null
      return
    }

    const client = new WSClient(
      (msg) => handleServerMessage(msg),
      (connected) => setConnected(connected),
      // 每次（重）连都用当前 token 换一张新票据，保证票据不会过期复用
      async () => {
        const current = useAuthStore.getState().token
        return current ? fetchWsTicket(current) : null
      },
    )
    client.connect()
    clientRef.current = client

    return () => client.disconnect()
  }, [handleServerMessage, setConnected, token])

  return clientRef
}
