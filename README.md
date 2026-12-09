# RjSi Android Client

Application Android native pour accéder à `https://rjsi.fr` dans une interface
reprenant la charte graphique du client RjSi pour Windows.

## Fonctionnalités

- Affichage du site RjSi dans une WebView Android
- Barre supérieure aux couleurs RjSi avec accès à l'accueil, aux réglages et à l'application
- Enregistrement optionnel de l'identifiant et du mot de passe
- Connexion automatique configurable
- Identifiants protégés par AndroidX Security/EncryptedSharedPreferences
- Restriction de navigation au domaine RjSi et aux fournisseurs Google/Microsoft
- Support du retour Android, des cookies persistants et du plein écran du contenu

## Compilation

```bash
./gradlew assembleDebug
```

L'APK de développement est produit dans
`app/build/outputs/apk/debug/app-debug.apk`.

## Release

Une release est créée automatiquement lorsqu'un tag `v*` est poussé. Le workflow
GitHub Actions construit une APK de développement signée avec la clé Android
debug puis la publie sous le nom `RjSi-Client-<version>.apk`.
