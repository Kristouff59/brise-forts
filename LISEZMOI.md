# Darts Arcade — appli Android (ex Brise-Forts)

Jeux de fléchettes Siège et Brèche pour cible Granboard (Bluetooth natif).

## Option 1 : GitHub (rien à installer)
1. Crée un dépôt vide sur github.com (par exemple `brise-forts`).
2. « Add file » > « Upload files » : glisse tout le contenu de ce dossier,
   y compris le dossier caché `.github`.
3. Onglet « Actions » : la compilation « Construire l'APK » démarre seule (3 à 5 min).
4. Ouvre la compilation terminée et télécharge « DartsArcade-apk » (un zip contenant `DartsArcade.apk`).

Si le dossier `.github` n'a pas été envoyé : onglet Actions > « set up a workflow yourself »,
colle le contenu de `.github/workflows/build-apk.yml`, puis valide.

## Option 2 : Android Studio
Ouvre ce dossier, puis menu Build > Build App Bundle(s) / APK(s) > Build APK(s).

## Installation sur le téléphone
Copie `DartsArcade.apk` sur le téléphone, ouvre-le, autorise « sources inconnues ».
Au premier lancement, accepte l'autorisation « Appareils à proximité » (Bluetooth).
Allume la Granboard : l'appli s'y connecte automatiquement.

La clé de signature `app/briseforts.keystore` est incluse pour que les mises à jour
s'installent par-dessus. Elle n'est pas secrète : ne l'utilise pas pour le Play Store.
