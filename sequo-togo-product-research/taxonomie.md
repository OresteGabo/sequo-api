# Taxonomie des articles emballés de Sequo

## Catégories actives dans Sequo Admin

Lecture publique vérifiée le **23 décembre 2026 (UTC)**. La liste contient les huit catégories actives à cette date, dans l’ordre renvoyé par le catalogue. `category` enregistre le code de la première colonne. Les libellés et les exemples servent à guider le choix dans le formulaire. [Catégories actives de Sequo](https://api.sequoservice.com/api/catalog/categories) · [Libellés du formulaire](https://github.com/OresteGabo/sequo-admin/blob/ebc1c06fe825d62013f960ba0ec9a5c985cd32f6/src/adminCatalog.ts#L64-L105)

| Code | Affichage anglais | Affichage français |
| --- | --- | --- |
| `food` | Food (grilled chicken, wraps) | Alimentation (poulet braisé, wraps) |
| `grocery` | Grocery (water, rice, canned food) | Épicerie (eau, riz, conserves) |
| `fashion` | Fashion (T-shirts, jeans) | Mode et vêtements (t-shirts, jeans) |
| `footwear` | Shoes (sneakers, sandals) | Chaussures (baskets, sandales) |
| `accessories` | Accessories (bags, jewelry) | Accessoires (sacs, bijoux) |
| `electronics` | Electronics (phones, cables) | Électronique (téléphones, câbles) |
| `pharmacy` | Care & health (masks, cotton wool) | Pharmacie et santé (masques, coton) |
| `home` | Home & baby (detergent, bleach) | Maison et bébé (lessive, javel) |

Le guide classe les boissons scellées vendues au détail et le riz sec dans Épicerie. Un plat de riz préparé par la boutique relève d’Alimentation et reste une offre de cette boutique. Une coque de téléphone relève d’Électronique et un bijou d’Accessoires. Vérifier la famille déjà enregistrée lorsqu’un produit peut relever de plusieurs catégories. [Guide des catégories](https://github.com/OresteGabo/sequo-admin/blob/ebc1c06fe825d62013f960ba0ec9a5c985cd32f6/src/productLibraryCategoryGuide.ts#L7-L59)

## Familles de produits et limites de la liste publique

Au 23 décembre 2026, la liste publique utilisée pour charger le sélecteur de familles comptait **74 références essentielles**. Elle contenait 59 références en `grocery`, 9 en `home`, 4 en `beauty` et 2 en `baby`. Ce total couvre uniquement les familles marquées essentielles. Les marques gérées et les articles en brouillon relèvent des routes réservées aux comptes Admin. [Familles essentielles publiques](https://api.sequoservice.com/api/catalog/product-references/essentials) · [Chargement des listes dans Admin](https://github.com/OresteGabo/sequo-admin/blob/ebc1c06fe825d62013f960ba0ec9a5c985cd32f6/src/ProductLibraryWorkspace.vue#L105-L124) · [Accès aux routes Admin et publiques](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/auth/SecurityConfig.kt#L147-L182)

| Famille vérifiée dans la liste publique | Identifiant | Catégorie de la famille |
| --- | --- | --- |
| Eau | `ref-water` | `grocery` |
| Riz | `ref-rice` | `grocery` |
| Lessive | `ref-laundry-detergent` | `home` |
| Savon | `ref-soap` | `home` |
| Shampooing | `ref-shampoo` | `beauty` |
| Couches | `ref-diapers` | `baby` |

`beauty` et `baby` figuraient parmi les familles essentielles, tandis que la liste des catégories actives ne les proposait pas. Les textes d’aide prévoient le cas où Beauté devient disponible. À l’enregistrement d’un article, le serveur reprend la catégorie de la famille si le champ `category` est vide, rejette une catégorie différente de celle de la famille et contrôle que la catégorie résolue est active. Par exemple, associer `ref-shampoo` à `pharmacy` ou `ref-diapers` à `home` serait rejeté par cette règle. Laisser ces correspondances en revue taxonomique et consigner le motif. [Règle famille–catégorie](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductClassification.kt#L12-L17) · [Validation de la catégorie active](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryService.kt#L288-L332)

La recherche publique de références propose des correspondances à partir d’un texte et peut retrouver des familles non essentielles. La création manuelle d’une famille enregistre une référence non essentielle et l’ajoute au sélecteur courant. Un rechargement complet recharge la liste des essentielles. Quand une famille déjà liée manque dans cette liste, le formulaire affiche son identifiant à la place du nom. L’absence d’une famille du sélecteur ne suffit donc pas pour conclure qu’elle doit être créée. [Recherche de références](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductReferences.kt#L68-L89) · [Création manuelle d’une famille](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryFamilies.kt#L33-L60) · [Choix de la famille dans le formulaire](https://github.com/OresteGabo/sequo-admin/blob/ebc1c06fe825d62013f960ba0ec9a5c985cd32f6/src/ProductLibraryEditor.vue#L604-L635)

## Vérification d’une suggestion dans le formulaire

1. Ouvrir **Catalogue → Bibliothèque de produits → Nouvel article emballé → Conditionnement et catégorie**. Choisir la catégorie puis chercher la famille. Le lien **Besoin d’aide pour choisir une catégorie ?** permet de consulter le guide en gardant la saisie en cours. Un changement de catégorie efface la famille et la sous-catégorie saisies pour que l’opérateur les confirme à nouveau.
2. Saisir la **Sous-catégorie** comme texte libre, avec un maximum de 100 caractères. Le formulaire propose « Boissons » comme exemple, sans liste de codes de sous-catégorie. La sous-catégorie peut être absente du brouillon et doit être renseignée pour publier. Pour une bouteille d’eau scellée, la combinaison à vérifier est `grocery` / `ref-water` / « Boissons », avec une contenance en mL ou L.
3. Dans les données de recherche, conserver le **code de catégorie** et l’**identifiant de famille** uniquement lorsqu’ils ont été vérifiés. Si une correspondance est provisoire, garder l’hypothèse en note, laisser l’identifiant incertain vide et orienter la suggestion vers la revue. Quand la famille manque, vérifier les références existantes avant d’en créer une manuellement dans une catégorie active. La présence d’une famille décrit le type de produit et ne confirme aucune marque ni aucun format exact.

[Changement de catégorie et choix de famille](https://github.com/OresteGabo/sequo-admin/blob/ebc1c06fe825d62013f960ba0ec9a5c985cd32f6/src/ProductLibraryEditor.vue#L79-L92) · [Contrôles du formulaire](https://github.com/OresteGabo/sequo-admin/blob/ebc1c06fe825d62013f960ba0ec9a5c985cd32f6/src/ProductLibraryEditor.vue#L589-L635) · [Conditions de publication](https://github.com/OresteGabo/sequo-api/blob/30747f43532b6465c011a5f98f9c2c5d4ab11a59/src/main/kotlin/dev/orestegabo/sequo_api/domain/catalog/ProductLibraryService.kt#L372-L380)
