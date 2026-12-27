// Interface d'administration du service d'annuaire (/admin/) : contrôles automatiques du RGAA 4.1.2.
// L'API est simulée ; les fichiers sont ceux du dépôt (ou ceux de ADMIN_STATIQUE, pour éprouver une autre version).
const path = require('path');
const { test, expect } = require('@playwright/test');
const { ORIGINE, servir, axe, contraste, couleurs, ESPACEMENT_10_12, debordements } = require('./outils');

const RACINE = path.resolve(process.env.ADMIN_STATIQUE
  || path.join(__dirname, '../../backend/directory-server/src/main/resources/static/admin'));

const ETAT = {
  organization: 'chu-exemple', nextSequence: 4, groups: ['nord', 'urgences'],
  boxes: [
    { boxId: 'box-a-7f3c2e9d', displayName: 'Box radiologie A', groups: ['nord'], status: 'ACTIVE', applied: 3,
      appliedAt: '2026-11-17T08:00:00Z', refused: null, refusal: null, reportedAt: '2026-11-17T08:05:00Z',
      software: { version: '0.16.0', sequence: 31, rejectedSequence: 0,
        launcher: { version: '0.16.0', sequence: 2, rejectedSequence: 0, base: 1 } } },
    { boxId: 'box-b-91aa04c1', displayName: 'Box urgences B', groups: ['urgences'], status: 'REVOKED', applied: 0,
      appliedAt: null, refused: 2, refusal: 'signature du document invalide', reportedAt: '2026-11-10T10:00:00Z',
      software: { version: '0.15.0', sequence: 30, rejectedVersion: '0.16.0', rejectedSequence: 31,
        launcher: { version: '0.15.0', sequence: 0, rejectedSequence: 0, base: 1 } } },
    { boxId: 'box-c-5d02be77', displayName: 'Box imagerie C', groups: [], status: 'NOT_YET_VALID', applied: null,
      appliedAt: null, refused: null, refusal: null, reportedAt: null },
  ],
  documents: [
    { sequence: 3, issuedAt: '2026-11-16T09:00:00Z', target: { all: false, boxes: ['box-a-7f3c2e9d'], groups: ['nord'] },
      author: 'Dr Martin', comment: 'scanner thorax prioritaire',
      priority: { default: 5, rules: [{ name: 'thorax', priority: 1, and: { Modality: 'CT' } }] }, routing: null,
      dicom: { nodes: [{ name: 'pacs-nord' }], outgoing: [], incoming: [{ name: 'tout' }] } },
  ],
};
const DEMANDES = [
  { boxId: 'box-d-0c1d', displayName: 'Box D', fingerprint: 'AB:CD:EF:01:23:45:67:89:AB:CD:EF:01', withCode: true,
    receivedAt: '2026-11-17T12:00:00Z' },
  { boxId: 'box-e-77fe', displayName: 'Box E', fingerprint: '10:32:54:76:98:BA:DC:FE:10:32:54:76', withCode: false,
    receivedAt: '2026-11-17T13:00:00Z' },
];

/** Ouvre /admin/ avec une API simulée. `brouillonRefuse` : le service refuse le brouillon. */
async function ouvrir(page, { etat = ETAT, demandes = DEMANDES, brouillonRefuse = false } = {}) {
  await servir(page, {
    racine: RACINE,
    prefixe: '/admin/',
    api: (chemin) => {
      if (chemin === '/admin/api/state') return { corps: etat };
      if (chemin === '/directory/v1/enrollment-requests') return { corps: demandes };
      if (chemin === '/admin/api/draft') {
        return brouillonRefuse ? { statut: 400, corps: { detail: 'Priorité : règle sans nom' } } : { corps: { sequence: 4 } };
      }
      if (chemin === '/admin/api/trial') {
        return { corps: { priority: 1, priorityRule: 'thorax', routingRule: 'chu-nord', destinations: ['box-b'] } };
      }
      return undefined;
    },
  });
  await page.goto(ORIGINE + '/admin/index.html');
  await expect(page.locator('#organisation')).toHaveText(etat.organization);
}

/** Ouvre un onglet de la page (box, brouillon, versions). */
async function onglet(page, nom) {
  await page.click(`[data-onglet="${nom}"]`);
  await expect(page.locator('#onglet-' + nom)).toBeVisible();
}

async function preparerEtEssayer(page) {
  await onglet(page, 'brouillon');
  await page.click('#preparer');
  await expect(page.locator('#prepare')).toBeVisible();
  await page.click('#essayer');
  await expect(page.locator('#resultat')).not.toBeEmpty();
}

test.describe('axe-core (critères RGAA détectables automatiquement)', () => {
  test('page chargée, document préparé, règles essayées', async ({ page }, testInfo) => {
    await ouvrir(page);
    await axe(page, testInfo, 'page chargée');
    await onglet(page, 'versions');
    await axe(page, testInfo, 'publier et versions');
    await onglet(page, 'brouillon');
    await page.click('#preparer');
    await expect(page.locator('#prepare')).toBeVisible();
    await axe(page, testInfo, 'document préparé');
    await page.click('#essayer');
    await expect(page.locator('#resultat')).not.toBeEmpty();
    await axe(page, testInfo, 'règles essayées');
  });

  test('annuaire vide et brouillon refusé', async ({ page }, testInfo) => {
    await ouvrir(page, { etat: { ...ETAT, boxes: [], groups: [], documents: [] }, demandes: [], brouillonRefuse: true });
    await axe(page, testInfo, 'annuaire vide');
    await onglet(page, 'brouillon');
    await page.click('#preparer');
    await expect(page.locator('#message')).toContainText('Brouillon refusé');
    await axe(page, testInfo, 'annuaire vide, brouillon refusé');
  });
});

test('5.4 : chaque tableau de données a un titre associé', async ({ page }) => {
  await ouvrir(page);
  const tableaux = await page.locator('table').all();
  expect(tableaux.length).toBeGreaterThan(0);
  for (const tableau of tableaux) {
    await expect(tableau).toHaveAccessibleName(/\S/);
  }
});

test('3.2 et 3.3 : contour des champs (3:1) et texte d\'exemple (4,5:1) contrastés', async ({ page }) => {
  await ouvrir(page);
  for (const champ of await page.locator('input[type=text], textarea').all()) {
    const id = await champ.getAttribute('id');
    const c = await couleurs(page, '#' + id);
    expect(contraste(c.bordure, c.fond), `3.3 : contour de #${id} sur le fond du champ`).toBeGreaterThanOrEqual(3);
    expect(contraste(c.bordure, c.fondParent), `3.3 : contour de #${id} sur le fond autour`).toBeGreaterThanOrEqual(3);
    if (await champ.getAttribute('placeholder')) {
      expect(contraste(c.texteExemple, c.fond), `3.2 : texte d'exemple de #${id}`).toBeGreaterThanOrEqual(4.5);
    }
  }
});

test('7.5 : messages de statut annoncés, y compris un message répété', async ({ page }) => {
  await ouvrir(page, { brouillonRefuse: true });
  const regions = ['#message', '#resultat'];
  const toujoursPresentes = async (moment) => {
    for (const r of regions) {
      const region = page.locator(r);
      await expect(region, `${r} (${moment})`).toHaveAttribute('role', 'status');
      expect(await region.evaluate((e) => e.hidden || getComputedStyle(e).display === 'none'),
        `${r} reste rendue (${moment}) : une région masquée n'est pas annoncée`).toBe(false);
    }
  };
  await toujoursPresentes('au chargement');

  await onglet(page, 'brouillon');
  // Même erreur deux fois : la région doit être vidée puis remplie de nouveau pour être annoncée la seconde fois.
  await page.evaluate(() => {
    window.textesMessage = [];
    new MutationObserver(() => window.textesMessage.push(document.querySelector('#message').textContent))
      .observe(document.querySelector('#message'), { childList: true, characterData: true, subtree: true });
  });
  for (let i = 0; i < 2; i++) {
    await page.click('#preparer');
    await expect.poll(() => page.evaluate(() => window.textesMessage.filter((t) => t.includes('refusé')).length))
      .toBe(i + 1);
  }
  const textes = await page.evaluate(() => window.textesMessage);
  expect(textes.slice(textes.findIndex((t) => t.includes('refusé'))), 'vidé entre deux messages identiques')
    .toContain('');
  await toujoursPresentes('après une erreur');

  await page.click('#essayer');
  await expect(page.locator('#resultat')).not.toBeEmpty();
  await toujoursPresentes('après un essai');
});

for (const [titre, style] of [['10.11 : lisible à 320 px de large', null],
  ['10.12 : lisible à 320 px avec l\'espacement du texte agrandi', ESPACEMENT_10_12]]) {
  test(titre + ', sans défilement horizontal', async ({ page }) => {
    await page.setViewportSize({ width: 320, height: 800 });
    await ouvrir(page);
    await preparerEtEssayer(page);
    if (style) await page.addStyleTag({ content: style });
    // Les tableaux de données et le code défilent dans leur propre zone (exception admise par le critère).
    expect(await debordements(page, ['.tableau', 'pre']), 'éléments hors de la largeur de la fenêtre').toEqual([]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(320);
  });
}

test('10.7 et 12.7 : lien d\'évitement en premier, focus toujours visible', async ({ page }) => {
  await ouvrir(page);
  await page.keyboard.press('Tab');
  const lien = page.locator(':focus');
  await expect(lien, '12.7 : premier élément du parcours au clavier').toHaveAttribute('href', '#contenu');
  await expect(lien).toBeInViewport();
  await page.keyboard.press('Enter');
  await expect(page.locator('#contenu'), '12.7 : le lien mène au contenu principal').toBeFocused();

  // 10.7 : chaque élément atteint au clavier garde un indicateur de focus, dans l'onglet le plus riche.
  await onglet(page, 'brouillon');
  const vus = new Set();
  for (let i = 0; i < 60; i++) {
    await page.keyboard.press('Tab');
    const f = await page.evaluate(() => {
      const e = document.activeElement;
      if (!e || e === document.body) return null;
      const s = getComputedStyle(e);
      return { cle: e.tagName + '#' + e.id + '=' + (e.value || e.textContent).slice(0, 30),
        visible: (s.outlineStyle !== 'none' && parseFloat(s.outlineWidth) > 0) || s.boxShadow !== 'none' };
    });
    if (!f || vus.has(f.cle)) break;
    vus.add(f.cle);
    expect(f.visible, '10.7 : indicateur de focus de ' + f.cle).toBe(true);
  }
  expect(vus.size, 'éléments atteints au clavier').toBeGreaterThan(10);
});

test.describe('thème clair seulement', () => {
  test.use({ colorScheme: 'dark' });
  test("système réglé en sombre : l'interface d'administration de l'annuaire reste claire", async ({ page }) => {
    await ouvrir(page);
    expect(await page.evaluate(() => matchMedia('(prefers-color-scheme: dark)').matches)).toBe(true);
    expect(await page.evaluate(() => getComputedStyle(document.body).backgroundColor)).toBe('rgb(230, 242, 239)');
    expect(await page.evaluate(() => getComputedStyle(document.documentElement).colorScheme)).toBe('light only');
  });
});

test('12.7 : aucun élément ne porte le nom d\'un onglet, qui sert d\'adresse', async ({ page }) => {
  await ouvrir(page);
  // Le navigateur y placerait le départ du clavier, au milieu de la page.
  const noms = await page.locator('[data-onglet]').evaluateAll((boutons) => boutons.map((b) => b.dataset.onglet));
  expect(noms).toEqual(['box', 'brouillon', 'versions']);
  for (const nom of noms) await expect(page.locator(`[id="${nom}"]`), nom).toHaveCount(0);
});

test('12.2 et 12.6 : onglets, page courante signalée, focus sur le titre, adresse retenue', async ({ page }) => {
  await ouvrir(page);
  const menu = page.getByRole('navigation', { name: 'Sections' });
  await expect(menu.getByRole('button', { name: /^Box et demandes/ })).toHaveAttribute('aria-current', 'page');
  await expect(menu.getByRole('button', { name: /^Box et demandes/ })).toHaveAccessibleName('Box et demandes 2 demandes');
  await menu.getByRole('button', { name: /^Publier et versions/ }).click();
  await expect(page.locator('#titre-versions')).toBeFocused();
  await expect(page).toHaveURL(/#versions$/);
  await expect(page.locator('#onglet-box')).toBeHidden();
  await page.reload();
  await expect(page.locator('#onglet-versions'), 'onglet retenu par l\'adresse').toBeVisible();
});

test('recherche dans les box et reprise d\'une version comme brouillon', async ({ page }) => {
  await ouvrir(page);
  await page.getByRole('searchbox', { name: 'Rechercher' }).fill('urgences');
  await expect(page.locator('#lignes-box tr:visible')).toHaveCount(1);
  await onglet(page, 'versions');
  await page.getByRole('button', { name: 'Reprendre comme brouillon la version n° 3' }).click();
  await expect(page.locator('#onglet-brouillon')).toBeVisible();
  await expect(page.locator('#priorite')).toBeFocused();
  await expect(page.locator('#priorite')).toHaveValue(/thorax/);
});

test('logiciel de chaque box : version, retard, mise à jour écartée', async ({ page }) => {
  await ouvrir(page);
  const lignes = page.locator('#lignes-box tr');
  await expect(lignes.nth(0).locator('td').nth(3)).toHaveText(/0\.16\.0.*n° 31 ; lanceur 0\.16\.0 \(n° 2\)$/);
  await expect(lignes.nth(1).locator('td').nth(3)).toContainText('la plus récente du parc : n° 31');
  await expect(lignes.nth(1).locator('td').nth(3)).toContainText('version 0.16.0 (n° 31) écartée');
  await expect(lignes.nth(2).locator('td').nth(3)).toHaveText('—'); // box antérieure
  // Une box révoquée ne compte pas dans l'indicateur.
  await expect(page.locator('.indicateur', { hasText: 'Logiciel à jour' })).toContainText('1 / 1');
});

test('lanceur des box : retard, essai manqué, base à réinstaller, serveur non lu', async ({ page }) => {
  const ilYA = (jours) => new Date(Date.now() - jours * 86400000).toISOString();
  const box = (nom, launcher) => ({ boxId: nom, displayName: nom, groups: [], status: 'ACTIVE', applied: 3,
    appliedAt: ilYA(1), refused: 0, refusal: null, reportedAt: ilYA(0),
    software: { version: '0.16.0', sequence: 31, rejectedSequence: 0, launcher } });
  await ouvrir(page, { etat: { ...ETAT, boxes: [
    box('a-jour', { version: '0.16.0', sequence: 2, rejectedSequence: 0, base: 2, serverReadAt: ilYA(1) }),
    box('en-retard', { version: '0.15.0', sequence: 0, rejectedSequence: 0, base: 1, serverReadAt: ilYA(13) }),
    box('ecarte', { version: '0.15.0', sequence: 1, rejectedVersion: '0.16.0', rejectedSequence: 2, base: 2 }),
    box('muette', { version: '0.16.0', sequence: 2, rejectedSequence: 0, base: 2, serverReadAt: ilYA(20.5) }),
    box('ancienne', undefined),
  ] } });
  const ligne = (nom) => page.locator('#lignes-box tr', { has: page.locator('strong', { hasText: new RegExp('^' + nom + '$') }) });
  await expect(ligne('a-jour')).toContainText('n° 31 ; lanceur 0.16.0 (n° 2)');
  await expect(ligne('a-jour')).not.toContainText('récent');
  await expect(ligne('en-retard')).toContainText("lanceur 0.15.0 d'origine, le plus récent du parc : n° 2");
  await expect(ligne('en-retard')).toContainText('installation à refaire sur place : base 1, la plus récente : 2');
  await expect(ligne('en-retard')).not.toContainText('non lu');
  await expect(ligne('ecarte')).toContainText("lanceur 0.16.0 (n° 2) écarté à l'essai");
  await expect(ligne('ecarte')).toHaveClass(/en-echec/);
  await expect(ligne('muette')).toContainText('serveur de mises à jour non lu depuis 20 jours');
  await expect(ligne('ancienne')).not.toContainText('lanceur');
  await expect(page.locator('#indicateurs')).toContainText('mise à jour écartée : ecarte');
});
