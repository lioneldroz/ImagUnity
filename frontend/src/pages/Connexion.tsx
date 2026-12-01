import { useId, useRef, useState, type FormEvent, type KeyboardEvent } from 'react'
import './Connexion.css'

/** Identité de la box affichée avant connexion : l'opérateur vérifie qu'il est sur la bonne box. */
export interface IdentiteBox {
  name: string
  organization: string | null
  version: string
  /** Empreinte de la clé publique de la box, en hexadécimal (affichée par groupes de 4). */
  fingerprint: string | null
}

interface Props {
  box: IdentiteBox
  /** Rejette avec un message lisible si la connexion échoue. */
  onConnect: (identifiant: string, motDePasse: string) => Promise<void>
}

function groupes(hex: string): string[] {
  const propre = hex.replace(/[^0-9a-f]/gi, '').toUpperCase()
  return propre.match(/.{1,4}/g) ?? []
}

export function Connexion({ box, onConnect }: Props) {
  const id = useId()
  const [identifiant, setIdentifiant] = useState('')
  const [motDePasse, setMotDePasse] = useState('')
  const [visible, setVisible] = useState(false)
  const [majuscules, setMajuscules] = useState(false)
  const [enCours, setEnCours] = useState(false)
  const [erreur, setErreur] = useState<string | null>(null)
  const champMotDePasse = useRef<HTMLInputElement>(null)

  const surTouche = (e: KeyboardEvent<HTMLInputElement>) => setMajuscules(e.getModifierState('CapsLock'))

  async function soumettre(e: FormEvent) {
    e.preventDefault()
    if (!identifiant || !motDePasse) {
      setErreur('Saisissez votre identifiant et votre mot de passe.')
      return
    }
    setEnCours(true)
    setErreur(null)
    try {
      await onConnect(identifiant, motDePasse)
    } catch (err) {
      setErreur(err instanceof Error ? err.message : 'Connexion impossible.')
      setMotDePasse('')
      champMotDePasse.current?.focus()
    } finally {
      setEnCours(false)
    }
  }

  const empreinte = box.fingerprint ? groupes(box.fingerprint) : []
  const idErreur = `${id}-erreur`
  const idMaj = `${id}-maj`

  return (
    <main className="connexion">
      <div className="connexion-boitier">
        <section className="plaque" aria-labelledby={`${id}-nom`}>
          <div className="plaque-tete">
            <span className="plaque-logo" aria-hidden="true">
              <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2"
                   strokeLinecap="round" strokeLinejoin="round">
                <rect x="3" y="4" width="18" height="7" rx="2" />
                <rect x="3" y="13" width="18" height="7" rx="2" />
                <path d="M7 7.5h.01M7 16.5h.01" />
              </svg>
            </span>
            <span className="plaque-marque">ImagUnity</span>
          </div>

          <h1 id={`${id}-nom`} className="plaque-nom">{box.name}</h1>
          {box.organization && <p className="plaque-org">{box.organization}</p>}

          <dl className="plaque-valeurs">
            <div className="plaque-empreinte">
              <dt>Empreinte de la clé</dt>
              <dd>
                {empreinte.length > 0 ? (
                  <code className="empreinte" aria-label={`Empreinte ${empreinte.join(' ')}`}>
                    {empreinte.map((g, i) => <span key={i}>{g}</span>)}
                  </code>
                ) : (
                  <span className="plaque-absent">Box pas encore enrôlée</span>
                )}
              </dd>
            </div>
            <div>
              <dt>Version</dt>
              <dd><code>{box.version}</code></dd>
            </div>
          </dl>
        </section>

        <form className="connexion-form" onSubmit={soumettre} noValidate aria-describedby={erreur ? idErreur : undefined}>
          <h2>Se connecter à la console</h2>

          {erreur && (
            <p id={idErreur} className="connexion-erreur" role="alert">
              {erreur}
            </p>
          )}

          <div className="connexion-champ">
            <label htmlFor={`${id}-id`}>Identifiant</label>
            <input
              id={`${id}-id`}
              name="username"
              autoComplete="username"
              autoCapitalize="none"
              spellCheck={false}
              autoFocus
              value={identifiant}
              onChange={(e) => setIdentifiant(e.target.value)}
              aria-invalid={erreur !== null && !identifiant ? true : undefined}
            />
          </div>

          <div className="connexion-champ">
            <label htmlFor={`${id}-mdp`}>Mot de passe</label>
            <div className="connexion-mdp">
              <input
                ref={champMotDePasse}
                id={`${id}-mdp`}
                name="password"
                type={visible ? 'text' : 'password'}
                autoComplete="current-password"
                value={motDePasse}
                onChange={(e) => setMotDePasse(e.target.value)}
                onKeyUp={surTouche}
                onKeyDown={surTouche}
                aria-invalid={erreur !== null ? true : undefined}
                aria-describedby={majuscules ? idMaj : undefined}
              />
              <button
                type="button"
                className="connexion-afficher"
                aria-pressed={visible}
                onClick={() => setVisible((v) => !v)}
              >
                {visible ? 'Masquer' : 'Afficher'}
              </button>
            </div>
            {majuscules && (
              <p id={idMaj} className="connexion-maj">Majuscules verrouillées</p>
            )}
          </div>

          <button type="submit" className="connexion-valider" disabled={enCours}>
            {enCours ? 'Connexion…' : 'Se connecter'}
          </button>

          <p className="connexion-aide">
            Mot de passe oublié : le responsable de la box peut le réinitialiser depuis l'interface locale.
          </p>
        </form>
      </div>

      <p className="connexion-pied">
        Avant de saisir votre mot de passe, vérifiez que l'empreinte correspond à celle de cette box dans l'annuaire.
      </p>
    </main>
  )
}
