import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './index.css'
import App from './App.tsx'
import { ApercuConnexion } from './pages/ApercuConnexion'

const queryClient = new QueryClient()

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      {window.location.hash === '#connexion' ? <ApercuConnexion /> : <App />}
    </QueryClientProvider>
  </StrictMode>,
)
