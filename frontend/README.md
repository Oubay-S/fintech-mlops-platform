# Fintech : Frontend (design 4, authentification et service client réels)

## Deux modes (`VITE_AUTH_MODE`)
- `demo` : données simulées, aucun backend.
- `api` : connexion, inscription, profil, recherche de destinataire, liste des agents et gestion des utilisateurs passent par le backend.
  Les soldes, transferts, demandes, cas de revue et audit restent simulés tant que les autres services ne sont pas branchés.

## Lancer avec le vrai backend
```bash
# 1. dans services/auth-service et services/customer-service
mvn spring-boot:run          # ports 8081 et 8082
# 2. dans le frontend
cp .env.example .env.local
npm install
npm run dev                  # http://localhost:3000
```

## Lancer sans backend (faux serveur)
```bash
npm run mock-auth            # port 8080
# .env.local : VITE_AUTH_MODE=api   et   VITE_GATEWAY=http://localhost:8080
npm run dev
```
Comptes : `salma` (client), `rania` (analyste), `admin`, mot de passe `motdepasse123`.

## Ce qui est branché
| Écran | Appel |
|---|---|
| Connexion, inscription, déconnexion, refresh | `POST /auth/login`, `/auth/register`, `/auth/logout`, `/auth/refresh` |
| Profil (client) | `GET` et `PUT /customers/me` |
| Envoyer / Demander : recherche | `POST /customers/lookup` |
| Retirer : agents | `GET /customers/agents` |
| Utilisateurs (admin) | `GET /customers`, `PATCH /customers/{id}/status`, `POST /admin/users` |

## Points à confirmer avec le backend
1. Le format de page de `GET /customers` est celui de Spring (`content`, `totalElements`), pas l'enveloppe `items` du document.
2. `AccountStatus` a une valeur de plus que le document : `SUSPENDED`.
3. `/customers/me`, `/customers/lookup` et `/customers/agents` sont réservés au rôle CUSTOMER : un analyste ou un admin n'a pas de profil modifiable.
4. Juste après l'inscription, `/customers/me` renvoie 404 quelques secondes : le frontend réessaie 30 s au maximum.
5. Un agent de retrait se crée avec `role: "AGENT"` (le service client en déduit le type d'agent).
