# Lot pilote · 100 conditionnements observés au Togo

Le relevé du **23 décembre 2026** contient **100 conditionnements distincts**, **46 marques**, **75 pages principales** et **11 lots multiples**. Une offre togolaise ou le catalogue d’un fabricant qui commercialise le format au Togo documente chaque ligne. Les assortiments et les formats retrouvés sur plusieurs sources ont servi à choisir les références. Les mesures se rapportent à l’emballage vendu. Aucun classement des ventes n’a été déduit.

| Rayon | Conditionnements retenus |
| --- | ---: |
| Eaux et boissons | 31 |
| Riz, farines et huiles | 28 |
| Conserves, épicerie et snacks | 27 |
| Entretien et hygiène | 14 |

Ouvrir l’[aperçu du personnel](pilot-100-preview.html) pour chercher par marque, produit, volume ou code. La fiche de chaque produit présente ses sources et les contrôles à faire. Les 21 fiches **À vérifier** restent dans le [fichier des pistes](pilot-100-leads.jsonl), en dehors du [fichier des 100](pilot-100.jsonl). Certaines sont bien vendues au Togo et attendent une décision de classification ou une clarification du conditionnement. Les [marques complémentaires](pilot-100-brands.jsonl) et les [sources complémentaires](pilot-100-sources.jsonl) se combinent avec les registres de départ.

## Formats repères pour un premier essai

- **Voltic**. La bouteille de **1,5 L** et le carton de **6 × 1,5 L** sont deux références. Dans le carton, saisir `1,5 L` par bouteille et `6` articles. Vérifier le code extérieur, car les fiches marchandes communes à plusieurs lots peuvent afficher un seul champ code-barres. [Fabricant Voltic](https://voltictogo.com/)
- **Tinaa**. Le grossiste décrit un carton de **50 sachets de 70 g**. Saisir `70 g` par sachet, `50` dans le nombre du lot et `Carton` comme emballage. Pour la fiche 210 g, demander d’abord si le devis porte sur l’unité ou sur un carton. [Fiche du carton Tinaa](https://ouboyasarl.com/product/tomate-tinaa-70-g-sachet/)
- **Chap Limonade**. La bouteille de verre et la canette contiennent chacune **33 cL**. Le registre privé rattache `0745760252206` à la bouteille et `0745760252213` à la canette. Conserver les zéros initiaux et recouper le code sur l’emballage. [Catalogue du fabricant](https://snb.tg/product/show/chap-limonade) · [Code de la bouteille](https://barcodesdatabase.org/barcode/0745760252206) · [Code de la canette](https://barcodesdatabase.org/barcode/0745760252213)
- **Kleena**. Pour le papier toilette, le paquet contient **10 rouleaux de 100 feuilles**. Le nombre de feuilles se rapporte au rouleau. Pour les deux rouleaux d’essuie-tout, saisir `1 unité` par rouleau et `2` articles. Les deux valeurs sont renseignées indépendamment dans le [fichier des 100](pilot-100.jsonl).

## Inyange · Contrôle des cinq formats demandés

Les recherches n’ont pas trouvé de preuve de vente ou de distribution au Togo pour ces cinq formats. Les documents rwandais orientent le contrôle, fiche par fiche.

| Format à vérifier | Élément retrouvé | Vérification locale |
| --- | --- | --- |
| Bouteille 500 mL | Contenance listée par le fabricant au Rwanda | Identifier un détaillant togolais et relever la matière et le code de sa bouteille. [Catalogue Inyange](https://www.inyangeindustries.com/brands/products/water-natural-mineral-water?pack=water-bottle-500) |
| Bouteille 1 L | Contenance listée par le même fabricant | Demander une fiche ou une étiquette recueillie au Togo pour ce format précis. [Catalogue Inyange](https://www.inyangeindustries.com/brands/products/water-natural-mineral-water?pack=water-bottle-500) |
| Carton de 12 bouteilles | Une offre rwandaise indique **12 × 500 mL** | Compter les bouteilles du carton complet et lire leur contenance. Garder la contenance du carton togolais à confirmer. [Offre Isokorigari Rwanda](https://www.isokorigari.com/inyange-mineral-water-500ml-12pcs-49749) |
| Bouteille en verre de 500 mL | Une offre distincte documente du verre de **33 cL** | Lire la matière et la contenance de la même bouteille. La fiche verre retrouvée ne rattache aucun 500 mL au verre. [Offre OneBasket Rwanda](https://onebasket.rw/kurry-kingdom-restaurant/product/kurrykingdom_inyange-glass-bottle-33cl) |
| Bonbonne annoncée de 18 L | Le fabricant et un détaillant rwandais indiquent **18,9 L** | Relever la mention exacte et vérifier si l’offre togolaise porte sur une bonbonne complète ou une recharge. [Catalogue Inyange](https://www.inyangeindustries.com/brands/products/water-natural-mineral-water?pack=water-bottle-500) · [Fiche Malo Stores](https://malostores.rw/shop?pro_id=163) |

## Vérifications à faire en priorité

1. **Confirmer les emballages bloqués ou conflictuels.** Obtenir une photo autorisée du carton Inyange, de son étiquette extérieure et d’une bouteille intérieure auprès d’un vendeur togolais. Pour les sardines Alborj, identifier laquelle des recettes visibles correspond à la fiche de vente de 125 g. Pour le flacon Glasfee 500 mL, vérifier la tête de pulvérisation. [Fiche Alborj](https://mivashop.com/mivashop/product/?id=466627&kind=concorde)
2. **Photographier les codes du niveau vendu.** Le code de la bouteille ou du sachet intérieur ne doit pas servir pour le carton. Deux GTIN sont documentés dans le registre Chap. Laisser vides les autres codes tant que l’emballage vendu n’a pas été rattaché à un GTIN fiable.
3. **Vérifier la famille Sequo et les soins.** 56 références du pilote ont une famille existante proposée et 44 demandent un choix dans Admin. La famille Eau ne couvre pas les jus et les sodas. Les références de soin ou de couches dont la classification reste incertaine sont dans les pistes. Chercher une famille active adaptée avant publication. [Taxonomie Sequo](../taxonomie.md)
4. **Peser le lot fermé.** Le poids brut de livraison reste vide sur les 100 fiches. Pesez le carton complet ou l’article fermé. Relevez les grammes sur la balance, emballage inclus. Le poids net de l’étiquette conserve son propre champ.
5. **Récupérer une photo approuvable et confirmer le rayon.** Les références web servent de preuves de recherche. Prendre une photo autorisée de l’emballage exact, puis faire approuver la couverture par le circuit existant. Vérifier la disponibilité réelle auprès du magasin lorsqu’une page ne documente que l’assortiment du fournisseur.

## Validation locale

Depuis `sequo-togo-product-research/`, après installation des dépendances du [README](../README.fr.md), vérifier les deux fichiers avec le registre et les compléments du lot.

```sh
python validate.py --batch batches/pilot-100.jsonl --supplement batches/pilot-100
python validate.py --batch batches/pilot-100-leads.jsonl --supplement batches/pilot-100
```

Les dossiers sont des références de saisie. Dans Admin, le personnel choisit un seul emballage, contrôle les valeurs, puis enregistre son brouillon par le formulaire habituel.
