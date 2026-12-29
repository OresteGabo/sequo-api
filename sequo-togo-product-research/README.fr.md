# Référentiel de recherche produits · Sequo Togo

Ce dossier prépare les fiches de recherche que le personnel pourra consulter avant de créer un article emballé dans Sequo Admin. Ouvrir le [guide produits Togo](releases/v1/guide-produits-togo.html) dans un navigateur. Les recherches et les filtres fonctionnent hors ligne. Les liens de preuve ouvrent les fiches d’origine lorsque la connexion est disponible.

Le [guide des champs](field-map.md), la [taxonomie vérifiée](taxonomie.md) et le [rapport de couverture des marques](brand-coverage.md) détaillent la méthode de saisie. Les preuves du [pilote](batches/pilot-100-evidence.md) et du [lot du Grand Lomé](batches/lome-epicerie-emballee-02-report.md) restent dans `batches/`. Les exemples fictifs se trouvent dans [fixtures](fixtures/).

## Consulter la version consolidée

- [Références produits](releases/v1/product-suggestions.jsonl), [marques](releases/v1/brands.jsonl) et [sources](releases/v1/sources.jsonl).
- [Manifeste](releases/v1/manifest.json) avec les volumes, les droits par source, les empreintes des fichiers et l’écart vers 10 000. Les identités exactes documentées au Togo avec une catégorie à confirmer figurent sous `awaitingCategory` et dans la ligne `UNASSIGNED`. Le nombre de produits par type de source peut se recouper lorsqu’une même référence a plusieurs preuves togolaises.
- [Revue des identités](releases/v1/identity-reviews.jsonl) avec les rapprochements, les divergences et les contrôles à faire. Une fiche avec conflit bloquant reste consultable et sort du total confirmé. Les fiches exactes avec une vérification complémentaire à faire forment un sous-ensemble des fiches confirmées.

Ces fichiers servent à la consultation et à la saisie manuelle. Le guide ne contient aucun formulaire d’envoi à Sequo Admin. Les fiches disponibles et les pistes restent consultables après la consolidation.

## Fichiers de collecte

| Fichier UTF-8 | Contenu et lien |
| --- | --- |
| [`product-suggestions.jsonl`](product-suggestions.jsonl) | Une référence `tgo-pack-…` par conditionnement recherché. `brandId` pointe vers la marque de recherche. Chaque justificatif indique un `sourceId`. |
| [`brands.jsonl`](brands.jsonl) | Une référence `tgo-brand-…` par marque identifiée. Renseigner son nom, ses variantes d’écriture et les sources. Fabricant et distributeur sont facultatifs. |
| [`sources.jsonl`](sources.jsonl) | Une référence `tgo-source-…` par fiche, document ou observation identifiable, avec la date de consultation, le lien ou la référence, le marché observé et les conditions de réutilisation. |
| [`schema/`](schema/) | Schémas JSON Schema 2020-12. Une ligne JSONL contient exactement un objet conforme au schéma du fichier correspondant. |

Attribuer un identifiant à la première collecte et le conserver lorsque le libellé ou les preuves changent. Concevoir les identifiants par lot pour éviter les collisions lors d’une collecte en parallèle. Ils servent aux liens entre fichiers. Rapprocher l’identifiant `brandId` de recherche d’une marque existante dans Admin avant de renseigner la marque de l’article. Les codes `category` et `familyId` correspondent à Sequo seulement si leur association est confirmée. Omettre toute donnée personnelle, offre vendeur, prix ou stock.

## Vérifier un conditionnement

1. Relever le nom et la marque imprimés, la variante, le type d’emballage et la quantité par article. Compter les articles qui constituent une seule unité vendue. Pour le carton d’essai, saisir **500 mL par bouteille** et **12 bouteilles**, soit `netQuantity: "500"`, `netUnit: "ML"` et `packCount: 12`.
2. Recopier le code imprimé sur l’emballage vendu, en conservant les zéros au début. Utiliser `SINGLE_ITEM` pour l’article vendu seul et `OUTER_PACK` pour le lot. Garder `barcode` à `null` tant que le lien entre le code et l’emballage exact reste incertain. Un code de bouteille observé sur un lot peut être conservé dans la preuve et accompagné d’une vérification du code extérieur.
3. Renseigner le poids brut uniquement s’il est mesuré ou documenté pour le lot entier, emballages compris. Le carton fictif pèse **6 460 g** dans son exemple de mesure. Cette valeur illustre le champ et ne sert à estimer aucun carton réel.
4. Consigner ce qui est connu et la vérification à faire pour les valeurs manquantes. `UNKNOWN` signifie que la marque reste à vérifier. `UNBRANDED` demande une preuve que l’article est vendu sans marque. Une absence de réponse ou de photo justifie un champ inconnu.
5. Si un lien photo aide à vérifier l’emballage, le conserver comme référence avec sa provenance. Les droits de réutilisation du texte et des images sont distincts. La référence ne déclenche aucun téléchargement ni téléversement. L’approbation de la couverture se fait dans Admin, après enregistrement du brouillon.

## Consigner les preuves et les champs à vérifier

Ajouter à `fieldEvidence` une entrée par champ renseigné. Une même source peut justifier plusieurs champs. `observedValue` reproduit le texte ou le nombre relevé, `observedUnit` garde l’unité d’origine ou `null`, et `locator` indique l’endroit précis, par exemple « Face avant, sous le nom » ou « Panneau latéral, sous le code-barres ». `observedOn` correspond à la date du relevé. `sourceDate` décrit la date de la fiche ou du document si elle est connue. `checkedOn` indique quand la source a été consultée. Les quantités normalisées vont dans `netQuantity` sous forme de chaîne décimale avec un point, comme `"0.5"`, même si l’étiquette indique `0,5 L`.

Les valeurs appuyées par une preuve directe utilisent `CONFIRMED`. Une proposition ou une divergence utilise `PROPOSED` ou `CONFLICTING`. Conserver les preuves concurrentes, laisser le champ incertain à `null` et ajouter une entrée `missingChecks` avec le champ, le motif et une action en français. Exemple pour `grossWeightGrams` avec le motif `MISSING`, « Pesez le carton fermé, avec ses douze bouteilles. » Quand une valeur est facultative et inutile pour ce produit, elle peut rester à `null` sans demander une recherche supplémentaire. On peut documenter ce choix avec `NOT_APPLICABLE`.

`identityStatus` décrit la précision de l’identité. `LEAD` signale une piste, `NEEDS_REVIEW` un conflit ou une précision à résoudre, et `EVIDENCE_BACKED` un emballage exact étayé. Pour une identité étayée, vérifier aussi les variantes et la matière quand elles différencient deux emballages similaires. `marketStatus` décrit séparément la disponibilité au Togo. `EVIDENCED` demande une source reliant ce conditionnement précis au marché togolais, avec un justificatif dans `fieldEvidence.marketStatus`. Une marque disponible au Togo ne prouve pas que tous ses formats y sont distribués. Lors de la consolidation, compter les identités distinctes étayées et observées au Togo, hors lignes `synthetic: true`.

## Vérifier les fichiers hors ligne

Depuis ce dossier, installer les dépendances dans un environnement Python local, puis vérifier la structure, les liens entre fichiers et les contrôles de saisie de base. Le validateur lit les fichiers de recherche et les schémas locaux.

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -r requirements.txt
python validate.py
python validate.py fixtures
python -m unittest discover -s tests
```

La validation technique vérifie notamment le format du GTIN, ses chiffres de contrôle et le niveau du lot lorsqu’il est connu. Confirmer l’attribution d’un code à un emballage, la présence du produit au Togo, la conformité à la taxonomie et les droits des médias reste un travail de revue. Les exemples servent uniquement aux tests. Les collaborateurs saisissent leurs articles individuellement dans Admin, via la création d’un brouillon puis les contrôles de publication existants.

## Reproduire une version

```sh
python reconcile.py --version v1
python reconcile.py --version v1 --check
python validate.py releases/v1
```

Le script lit les trois registres d’entrée à la racine et les lots sous `batches/`, avec le pilote en premier. Les fichiers de pistes et les compléments de marques et de sources sont chargés à côté de leur lot. Pour fixer la chronologie d’une nouvelle version, passer les fichiers l’un après l’autre avec `--batch`, par exemple `--batch batches/pilot-100.jsonl --batch batches/lome-epicerie-emballee-02.jsonl`, puis ajouter le nouveau lot à la fin. Cet ordre conserve le premier identifiant de recherche lorsqu’une même identité est confirmée plusieurs fois. `--check` compare le résultat fichier par fichier. Après ajout ou correction de données, publier sous un nouveau numéro de version pour conserver la référence précédente.

Le registre `identity-review.jsonl` conserve les mises en attente motivées du personnel. Chaque entrée désigne la fiche retenue pour revue, les candidates proches, les sources et le contrôle à effectuer. Le rapprochement compare la quantité normalisée et les dimensions du pack. Conserver des fiches distinctes lorsqu’un GTIN, un matériau, une variante ou un niveau de vente se contredit. Le code original reste une chaîne de texte, y compris les zéros au début.

Si un membre habilité fournit un export d’identités de la bibliothèque, ajouter `--library-export /chemin/identites-bibliotheque.jsonl`. Chaque objet JSONL doit contenir `id` et `name`. Il peut contenir `nameFr`, `nameEn`, `aliases`, `brandName`, `unbranded`, `category`, `familyId`, `variant`, `packType`, `packagingMaterial`, `netQuantity` sous forme de texte, `netUnit`, `packCount` et `barcode` avec `value` et `level`. Fournir uniquement ces champs d’identité. Le contrôle donne des références à comparer dans Admin, sans créer de lien ni consulter le serveur.
