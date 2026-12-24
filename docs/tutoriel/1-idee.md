# 1. L'idée en cinq minutes

[Sommaire](README.md) · Suivant : [Les composants, un par un](2-composants.md)

## Le problème

Une patiente passe un scanner à l'hôpital Nord. Le spécialiste qui doit le lire travaille à l'hôpital Sud. Il faut lui envoyer l'examen : des centaines d'images, parfois plusieurs gigaoctets, et des données de santé.

Dans chaque hôpital, les images sont rangées dans un serveur appelé **PACS**. Les deux PACS parlent la même langue, **DICOM**, mais ils ne peuvent pas se joindre : chacun est enfermé dans le réseau de son hôpital, derrière un **pare-feu** qui bloque ce qui vient d'Internet.

| Solution habituelle | Ce qui gêne |
|---|---|
| Graver un CD | Lent, se perd, s'oublie |
| Ouvrir un port dans le pare-feu | Une porte de plus à surveiller, exposée à Internet |
| Monter un VPN entre les hôpitaux | À négocier et à maintenir pour chaque paire d'établissements |

## L'idée : la poste restante

Avec la poste restante, l'expéditeur dépose un colis au bureau de poste et le destinataire vient le chercher quand il veut. Ils n'ont pas à se rencontrer, et personne n'entre chez personne.

ImagUnity fait la même chose, avec un colis **que le bureau de poste ne peut pas ouvrir** :

```mermaid
flowchart LR
    PN["PACS<br>hôpital Nord"] --> BN["Box Nord<br>emballe et ferme à clé"]
    BN -- "dépose" --> R["Relais<br>garde le colis fermé"]
    BS["Box Sud<br>ouvre et vérifie"] -- "vient chercher" --> R
    BS --> PS["PACS<br>hôpital Sud"]
```

Les flèches vers le relais montrent **qui prend l'initiative**. Les deux box appellent le relais ; le relais n'appelle jamais personne. C'est ce qui évite d'ouvrir une porte dans les pare-feu.

| À la poste | Dans ImagUnity |
|---|---|
| Le guichet de chaque établissement | La **box** |
| Le bureau de poste | Le **relais** |
| L'annuaire certifié des destinataires | L'**annuaire** |
| La personne qui certifie l'annuaire | Le **responsable de l'organisation** |
| Le colis fermé à clé | Le **paquet chiffré** |
| L'avis de passage | L'**annonce** |
| L'accusé de réception signé | L'**accusé** |

## Ce que ça garantit

- **Aucune porte ouverte.** Les box n'ouvrent que des connexions vers l'extérieur, en HTTPS, comme un navigateur web.
- **Le relais ne lit rien.** L'examen est chiffré avant de quitter l'hôpital Nord, et seule la box Sud a la clé.
- **On sait à qui on parle.** Une box ne fait confiance qu'aux box certifiées par la signature du responsable.
- **Chacun son rythme.** Si la box Sud est éteinte, le colis l'attend, dans la limite de sa durée de séjour (72 heures par défaut).
- **On sait que c'est arrivé.** L'accusé confirme que toutes les images ont été reçues, vérifiées et remises au PACS.

## Ce que ça ne fait pas

- **Ce n'est pas un PACS** : les examens passent par la box, elle ne les archive pas.
- **Ce n'est pas une visionneuse** : les images se regardent dans les logiciels habituels.
- **Tout n'est pas invisible pour le relais** : il ne lit pas le contenu, mais il voit quelle box dépose, dans quelle boîte aux lettres, quand, et quel volume.

## À retenir

> Le Nord dépose un colis fermé, le Sud vient le chercher. Entre les deux, le relais garde sans pouvoir lire, et l'annuaire dit qui est qui.

Suivant : [Les composants, un par un](2-composants.md)
