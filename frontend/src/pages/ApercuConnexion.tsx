import { Connexion } from './Connexion'

/** Aperçu de la page de connexion (#connexion) : données d'exemple, la connexion échoue toujours. */
export function ApercuConnexion() {
  return (
    <Connexion
      box={{
        name: 'Box Radiologie Nord',
        organization: 'CHU de Lyon',
        version: '0.15.0',
        fingerprint: '3f2a9c11e04b7d58a6c3219f0be47d2c',
      }}
      onConnect={() => new Promise((_, reject) =>
        setTimeout(() => reject(new Error('Identifiant ou mot de passe incorrect.')), 600))}
    />
  )
}
