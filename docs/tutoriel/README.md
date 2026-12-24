# ImagUnity expliqué simplement

Ce tutoriel explique ImagUnity à quelqu'un qui n'y connaît rien : à quoi ça sert, qui fait quoi, ce qui arrive à un examen entre deux hôpitaux, et comment c'est construit. Aucune connaissance en DICOM, en réseau ou en cryptographie n'est nécessaire au départ.

## Les chapitres

| | Chapitre | Vous saurez… | Lecture |
|---|---|---|---|
| 1 | [L'idée en cinq minutes](1-idee.md) | quel problème ImagUnity résout, et comment | 5 min |
| 2 | [Les composants, un par un](2-composants.md) | à quoi servent la box, le relais, l'annuaire et les autres | 15 min |
| 3 | [Le voyage d'un examen](3-voyage-examen.md) | ce qui se passe, étape par étape, entre les deux PACS | 10 min |
| 4 | [Les cas d'usage](4-cas-usages.md) | quoi faire dans chaque situation, y compris quand ça va mal | 20 min |
| 5 | [Sous le capot](5-technique.md) | comment marchent le chiffrement, le protocole et le code | 20 min |
| 6 | [Essayer soi-même](6-essayer.md) | faire voyager un examen fictif sur votre machine | selon l'essai |
| | [Glossaire](glossaire.md) | le sens de chaque mot technique, en une phrase | à consulter |

## Par où commencer

| Vous êtes… | Lisez |
|---|---|
| curieux, direction, DPO | 1, puis 3 |
| équipe d'imagerie, utilisateur de la console | 1, 3 et 4 |
| responsable de l'organisation | 1, 2 et 4, puis le [guide du responsable](../guides/guide-responsable.md) |
| installateur ou exploitant | 1, 2 et 4, puis les guides d'installation du [site central](../guides/installation-site-central-rocky10.md) et de la [box](../guides/installation-box-rocky10.md) |
| développeur ou auditeur | tout, puis la [référence](../README.md#référence--comment-ça-marche) |

Vous préférez regarder ? Les [films explicatifs](../films/README.md) racontent la même chose en six vidéos de deux à trois minutes.

## Ce que ce tutoriel n'est pas

Il simplifie, et le dit quand c'est important. Pour installer, suivez les guides ; pour le détail exact, la référence fait foi. Chaque chapitre donne les liens utiles.

Les exemples suivent deux établissements fictifs, l'**hôpital Nord** et l'**hôpital Sud**, dans l'organisation « chu-exemple ». Toutes les données sont synthétiques. ImagUnity n'a pas encore passé son audit de sécurité externe : **n'y faites pas circuler de vrais examens**.
