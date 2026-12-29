# Guide de saisie · Nouvel article emballé

Correspondance vérifiée sur l’éditeur Sequo Admin `ebc1c06` et le contrat API `30747f4`. Les exemples de valeurs ci-dessous sont fictifs. Démarrez dans **Catalogue → Bibliothèque de produits → Nouvel article emballé**. Le [tableau des catégories et familles](taxonomie.md) reprend les données publiques observées.

## 1. Identité

Un brouillon peut être enregistré avec un nom exploitable. L’éditeur utilise le nom français comme nom principal si celui-ci est vide. Le serveur reçoit toujours `name`, une clé de relance et l’identité de l’administrateur autorisé. Il enregistre automatiquement le motif initial de création.

| Champ dans Admin · English label | Champ API ou contrôle | Brouillon | Publication | Exemple de saisie |
| --- | --- | --- | --- | --- |
| Nom du produit · Product title | `name` · 120 caractères maximum selon l’API, au moins une lettre ou un chiffre | Requis, avec possibilité d’utiliser le nom français dans l’éditeur | Le nom est déjà enregistré | Eau de source Aqualume Démo ZQ7 |
| Nom en français (facultatif) · French title (optional) | `nameFr` · 120 caractères maximum selon l’API | Facultatif | Facultatif | Eau de source en bouteille |
| Marque · Brand | `brandId` · choisir une marque gérée existante ou créer une marque via l’action dédiée | Facultatif | Marque gérée ou article explicitement sans marque | Choisir Aqualume Démo ZQ7 dans le sélecteur après confirmation |
| Article sans marque · Unbranded item | `unbranded` · case à cocher, incompatible avec une marque sélectionnée | Facultatif | Remplace une marque seulement si l’emballage est vérifié sans marque | Cocher après examen de l’emballage |
| Variante ou formulation · Variant or formulation | `variant` · 100 caractères maximum | Facultatif | Facultatif et déterminant si deux emballages se ressemblent | Plate · Bouteille en verre |
| Code-barres (facultatif) · Barcode (optional) | `barcode` · texte ASCII de 8, 12, 13 ou 14 chiffres avec une clé valide. Garder les zéros initiaux | Facultatif | Facultatif | Copier le code de l’emballage vendu après vérification, ou laisser vide |
| Alias de recherche, un par ligne · Search aliases, one per line | `aliases` · au plus 15 valeurs de 120 caractères par valeur, la zone de texte est limitée à 2 000 caractères | Facultatif | Facultatif | `eau plate en bouteille` sur une ligne, `eau de source` sur la suivante |
| Description (facultative) · Description (optional) | `description` · 2 000 caractères maximum | Facultatif | Facultatif | Still spring water in a 500 mL glass bottle. |
| Description en français (facultative) · French description (optional) | `descriptionFr` · 2 000 caractères maximum | Facultatif | Facultatif | Eau de source plate en bouteille de verre de 500 mL. |

Le dialogue **Nouvelle marque / New brand** demande **Nom de la marque / Brand name** et propose **Alias de la marque (facultatifs, un par ligne) / Brand aliases (optional, one per line)**. Les limites sont 120 caractères pour le nom et 15 alias de 120 caractères chacun. Exemple de nom « Aqualume Démo ZQ7 » et d’alias « Aqualume ZQ7 ». **Créer et sélectionner** enregistre une marque séparément, avec son propre motif automatique de création. **Comparer les articles similaires / Compare similar items** aide à repérer une fiche existante avant de créer un brouillon.

[Champs d’identité](https://github.com/OresteGabo/sequo-admin/blob/ebc1c06fe825d62013f960ba0ec9a5c985cd32f6/src/ProductLibraryEditor.vue#L495-L583) · [Contrat de saisie](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryContracts.kt#L75-L111) · [Règles de formats et de doublons](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryRules.kt#L29-L134)

## 2. Conditionnement et catégorie

| Champ dans Admin · English label | Champ API ou contrôle | Brouillon | Publication | Exemple de saisie |
| --- | --- | --- | --- | --- |
| Catégorie · Category | `category` · code actif. La catégorie de la famille peut être déduite si ce champ est vide | Facultatif | Catégorie active requise | Épicerie, `grocery` |
| Sous-catégorie · Subcategory | `subcategory` · texte de 100 caractères maximum | Facultatif | Requis | Boissons |
| Famille de produits · Product family | `familyId` · référence existante dans la même catégorie | Facultatif | Requis | Eau, `ref-water` |
| Type d’emballage · Packaging form | `packType` · une valeur du sélecteur ci-dessous | Facultatif | Requis | `BOTTLE` pour une bouteille vendue seule, `CARTON` pour le carton vendu entier |
| Quantité nette par article · Net amount per item | `netQuantity` · nombre strictement positif, jusqu’à 1 000 000, avec au plus 6 décimales. Nombre entier pour `UNIT` | Facultatif | Requis | `500` par bouteille dans un carton de douze bouteilles |
| Unité · Unit | `netUnit` · `ML`, `L`, `G`, `KG`, `UNIT`. L’eau de la famille `ref-water` utilise `ML` ou `L` | Facultatif | Requis | `ML`, affiché mL |
| Nombre d’articles dans le lot vendu · Items in one selling pack | `packCount` · entier de 1 à 1 000 | Facultatif | Requis | `1` pour la bouteille seule ou `12` pour le carton complet |
| Poids brut pour la livraison (g, facultatif) · Gross delivery weight (g, optional) | `grossWeightGrams` · entier de 1 à 1 000 000 g pour la totalité du lot vendu, emballages compris | Facultatif | Facultatif | `6460` si une pesée du carton complet a donné 6 460 g |

Types enregistrés par le formulaire `BOTTLE` (bouteille), `CAN` (canette), `BAG` (sac), `BOX` (boîte), `JAR` (bocal), `POUCH` (pochette), `CARTON` (carton), `TUB` (pot), `SACHET` (sachet), `PACK` (lot), `TIN` (boîte métallique), `TUBE` (tube), `OTHER` (autre). L’aperçu **Lot vendu / Selling pack** se calcule à partir des champs. Exemple `12 × 500 mL`.

Si aucune famille ne convient après vérification, **Créer une famille / Create family** propose **Nom de la famille / Family name** et **Motif de création de la famille / Reason for creating the family**. Le serveur accepte un nom de 120 caractères maximum contenant au moins deux lettres ou chiffres après normalisation, une catégorie active et un motif valide. Exemple de motif « Cette catégorie ne contient pas encore de famille pour ce type de produit. » Vérifier d’abord si une famille existe dans la [taxonomie](taxonomie.md).

L’identité exacte tient compte de la famille, de la marque ou du statut sans marque, de la variante, du format, de la quantité normalisée et du décompte. `0,5 L` et `500 mL` sont équivalents à identité égale. Le plastique et le verre partagent la valeur `BOTTLE`. Quand la matière distingue deux emballages, la mentionner dans la variante vérifiée pour que les fiches restent distinctes. L’API vérifie aussi l’unicité du GTIN indépendamment de l’identité du lot. Avant de corriger un conditionnement publié, vérifier les règles de correction et les offres existantes.

[Champs de conditionnement](https://github.com/OresteGabo/sequo-admin/blob/ebc1c06fe825d62013f960ba0ec9a5c985cd32f6/src/ProductLibraryEditor.vue#L585-L685) · [Contraintes d’identité](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryService.kt#L288-L340) · [Règles de création de famille](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryFamilies.kt#L33-L60)

## 3. Photos

L’envoi est possible après l’enregistrement du brouillon. La pièce jointe doit être un JPEG valide de 8 Mio maximum et la galerie accepte jusqu’à 12 photos. Admin demande de vérifier le visuel de l’emballage exact avant de l’approuver.

| Champ dans Admin · English label | Format ou contrôle | Brouillon | Publication | Exemple de saisie |
| --- | --- | --- | --- | --- |
| Photo principale (couverture) · Main photo (cover) | JPEG dont on voit clairement l’emballage complet | Après enregistrement, facultatif pour le brouillon | Couverture approuvée requise | Photographier de face le carton entier pour la fiche carton |
| Photos de détail (facultatives) · Detail photos (optional) | JPEG du dos, de l’étiquette ou du code | Facultatif | Facultatif | Photographier le code extérieur du carton |
| Source de l’image ou motif de validation · Image source or review reason | Texte de 300 caractères dans l’éditeur, provenance à l’envoi puis motif pour les actions de gestion | Requis pour envoyer ou gérer une photo | Requis pour approuver la couverture | « Photo du carton exact prise par notre équipe » ou « Code extérieur et contenance vérifiés sur la photo » |
| J’ai vérifié que la photo sélectionnée correspond exactement à cet emballage · I reviewed the selected photo and confirmed it matches this exact pack | Case de confirmation après ouverture de l’aperçu | Requise dans l’éditeur pour approuver une photo | Nécessaire pour désigner la photo de couverture dans l’éditeur | Comparer matière, formulation, contenance et décompte avec le lot en main |

[Contrôles de l’éditeur Photos](https://github.com/OresteGabo/sequo-admin/blob/ebc1c06fe825d62013f960ba0ec9a5c985cd32f6/src/ProductLibraryEditor.vue#L705-L789) · [Téléversement et approbation](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryService.kt#L178-L214)

## 4. Vérification et publication

| Champ dans Admin · English label | Format ou contrôle | Brouillon | Publication ou gestion | Exemple de saisie |
| --- | --- | --- | --- | --- |
| Motif de la correction · Reason for this correction | `reason` · jusqu’à 500 caractères | Automatique à la création, requis pour modifier une fiche enregistrée | Requis pour enregistrer une correction, avec la révision actuelle | Contenance de la bouteille corrigée de 500 mL à 1 L après vérification de l’étiquette. |
| Motif de publication · Reason for publication | `reason` distinct de la correction · jusqu’à 500 caractères | Sans objet | Requis avec la révision actuelle, une couverture approuvée et les champs obligatoires | Emballage, code extérieur et couverture comparés au carton en stock. |
| Motif du retrait · Reason for retirement | `reason` · jusqu’à 500 caractères | Sans objet pour la création du brouillon | Requis pour retirer un article | L’ancien conditionnement n’est plus distribué. |
| Référence de l’article de remplacement publié (facultative) · Published replacement reference (optional) | `replacementItemId` · autre article publié de la même famille | Sans objet | Facultatif lors du retrait | Coller la référence de la fiche publiée du nouveau conditionnement, après vérification |

Les étapes affichent le récapitulatif et les conditions qui restent à remplir. L’éditeur gère la clé de relance et la révision. L’enregistrement et les changements de statut utilisent les contrôles d’accès de la bibliothèque. Le brouillon peut rester incomplet et la publication reste une action distincte, réservée aux rôles autorisés.

[Conditions serveur de publication](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryService.kt#L151-L175) · [Liste des éléments requis](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryService.kt#L372-L381)

## Informations réservées à la recherche

Le fichier conserve l’identifiant de recherche, le fabricant ou distributeur éventuel, la matière, les traductions supplémentaires, le niveau du GTIN, les sources et les contrôles à faire. Admin possède un titre et une description de base, avec des champs français facultatifs. Choisir les valeurs à préremplir dans les champs existants. `nameEn` et `descriptionEn` restent des valeurs de recherche tant que l’éditeur ne propose pas de champs dédiés. `packagingMaterial` peut éclairer le texte de la variante après validation. `brandId` dans la recherche renvoie au registre des marques de ce dossier. Le champ API `brandId` reçoit l’identifiant d’une marque existante dans Sequo après confirmation par le personnel. Les quantités nettes conservées sous forme de texte décimal dans la recherche sont envoyées à l’API comme nombres lorsque le formulaire est utilisé.
