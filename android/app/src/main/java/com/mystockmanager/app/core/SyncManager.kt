package com.mystockmanager.app.core

import android.util.Log
import com.mystockmanager.app.data.local.AppDatabase
import com.mystockmanager.app.data.local.entities.*
import com.mystockmanager.app.data.remote.SyncMessage
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SyncManager @Inject constructor(
    private val db: AppDatabase,
    private val sessionManager: SessionManager
) {
    private val client = HttpClient(OkHttp) {
        install(WebSockets)
    }
    
    private val deviceId = UUID.randomUUID().toString()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val json = Json { ignoreUnknownKeys = true }

    /** Message en attente d'envoi, avec l'id de l'entité concernée (null pour les préférences). */
    private class Outgoing(val message: SyncMessage, val entityId: String?)

    private val outgoingChannel = Channel<Outgoing>(Channel.BUFFERED)

    /**
     * Ids d'entités modifiées localement mais pas encore envoyées au relais. Le nettoyage
     * via sync_catalog ne doit jamais les supprimer : le serveur ne les connaît pas encore.
     */
    private val pendingIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Boucle de connexion courante ; un seul exemplaire à la fois. */
    private var syncJob: Job? = null

    init {
        Log.i("Sync", "SyncManager initialisé avec deviceId: $deviceId")
    }

    @Synchronized
    fun startSync() {
        val guid = sessionManager.getSyncGuid()
        if (guid == null) return
        // Déjà démarrée (ex. recréation de l'activité) : ne pas ouvrir une 2e connexion.
        if (syncJob?.isActive == true) return

        syncJob = scope.launch {
            val loopJob = coroutineContext.job
            while (isActive) {
                try {
                    // Le device_token (§4.4/§5.4 du cahier des charges) permet au relais de
                    // vérifier l'appareil avant d'accepter la connexion sur ce salon.
                    val token = sessionManager.getDeviceToken().orEmpty()
                    client.webSocket("wss://sync.noshi.be/$guid?device=android_native&token=$token") {
                        Log.i("Sync", "--- CONNECTÉ EN KOTLIN NATIF ---")

                        val sendJob = launch {
                            for (out in outgoingChannel) {
                                try {
                                    send(Frame.Text(json.encodeToString(out.message)))
                                    out.entityId?.let { pendingIds.remove(it) }
                                } catch (e: Exception) {
                                    // Échec d'envoi : on remet le message en file pour la prochaine
                                    // connexion, sauf si la synchro a été arrêtée volontairement
                                    // (déconnexion / changement de foyer) — il serait alors destiné
                                    // à un autre salon.
                                    if (loopJob.isActive) outgoingChannel.trySend(out)
                                    break
                                }
                            }
                        }

                        val heartbeatJob = launch {
                            while (isActive) {
                                delay(30000)
                                try {
                                    send(Frame.Text(json.encodeToString(SyncMessage("system", "ping", "{}", deviceId))))
                                } catch (e: Exception) {}
                            }
                        }

                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                handleIncomingMessage(frame.readText())
                            }
                        }

                        heartbeatJob.cancel()
                        sendJob.cancel()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Sync", "Connexion perdue : ${e.message}")
                }
                // Délai systématique avant de retenter, que la connexion précédente se
                // soit terminée normalement (ex. token refusé par le relais) ou en erreur —
                // évite une boucle de reconnexion immédiate en cas de rejet d'authentification.
                delay(5000)
            }
        }
    }

    private suspend fun handleIncomingMessage(text: String) {
        try {
            val message = json.decodeFromString<SyncMessage>(text)
            if (message.origin == deviceId) return
            
            if (message.type == "system") {
                if (message.action == "sync_catalog") {
                    handleSyncCatalog(message.data)
                }
                return
            }

            Log.i("Sync", "Donnée reçue : ${message.type} (${message.action})")
            
            withContext(Dispatchers.IO) {
                when (message.type) {
                    "item" -> {
                        val entity = json.decodeFromString<ItemEntity>(message.data)
                        if (message.action == "put") db.itemDao().insertItem(entity)
                        else if (message.action == "delete") db.itemDao().deleteItem(entity)
                    }
                    "storage" -> {
                        val entity = json.decodeFromString<StorageEntity>(message.data)
                        if (message.action == "put") db.storageDao().insertStorage(entity)
                        else if (message.action == "delete") db.storageDao().deleteStorage(entity)
                    }
                    "shop" -> {
                        val entity = json.decodeFromString<ShopEntity>(message.data)
                        if (message.action == "put") db.shopDao().insertShop(entity)
                        else if (message.action == "delete") db.shopDao().deleteShop(entity)
                    }
                    "domicile" -> {
                        val entity = json.decodeFromString<DomicileEntity>(message.data)
                        if (message.action == "put") db.domicileDao().insertDomicile(entity)
                        else if (message.action == "delete") db.domicileDao().deleteDomicile(entity)
                    }
                    "unit" -> {
                        val entity = json.decodeFromString<UnitEntity>(message.data)
                        if (message.action == "put") db.unitDao().insertUnit(entity)
                        else if (message.action == "delete") db.unitDao().deleteUnit(entity)
                    }
                    "shopping" -> {
                        val entity = json.decodeFromString<ShoppingEntity>(message.data)
                        if (message.action == "put") db.shoppingDao().insertShoppingItem(entity)
                        else if (message.action == "delete") db.shoppingDao().deleteShoppingItem(entity)
                    }
                    "preferences" -> {
                        val remote = json.decodeFromString<PreferenceEntity>(message.data)
                        // Les userId locaux diffèrent d'un appareil à l'autre et thème/langue/format de
                        // date/notifications sont propres à chaque appareil : on ne fusionne que les
                        // réglages liés au foyer, dans les préférences de l'utilisateur local.
                        val localId = sessionManager.getUserId().toString()
                        if (localId != "-1") {
                            val local = db.preferenceDao().getPreferences(localId).first() ?: PreferenceEntity(localId)
                            db.preferenceDao().insertPreferences(
                                local.copy(
                                    defaultUnit = remote.defaultUnit,
                                    defaultStorageId = remote.defaultStorageId,
                                    activeDomicileId = remote.activeDomicileId,
                                    isShoppingAggregated = remote.isShoppingAggregated
                                )
                            )
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Sync", "Erreur traitement message: ${e.message}")
        }
    }

    private suspend fun handleSyncCatalog(catalogData: String) {
        // Un catalogue vide ou illisible ne doit jamais vider la base locale : on ne
        // peut pas distinguer « foyer vide » d'une réponse tronquée, donc on ignore.
        if (catalogData.isBlank()) {
            Log.w("Sync", "Catalogue vide reçu : nettoyage ignoré")
            return
        }

        val pairs = catalogData.split(",").filter { it.contains(":") }
        val validIdsByType = pairs
            .map { it.trim().split(":", limit = 2) }
            .groupBy({ it[0] }, { it[1] })

        if (pairs.isEmpty()) {
            Log.w("Sync", "Catalogue sans entrée exploitable : nettoyage ignoré")
            return
        }

        Log.i("Sync", "Nettoyage via catalogue reçu : ${pairs.size} objets valides")

        // Un élément est supprimé seulement s'il est absent du catalogue ET qu'il n'est pas
        // en attente d'envoi (créé/modifié localement, hors ligne ou juste avant la connexion).
        fun shouldDelete(id: String, valid: List<String>) = !valid.contains(id) && !pendingIds.contains(id)

        withContext(Dispatchers.IO) {
            // Items
            val validItems = validIdsByType["item"] ?: emptyList()
            db.itemDao().getAllItems().first().forEach { local ->
                if (shouldDelete(local.id, validItems)) db.itemDao().deleteItem(local)
            }
            // Storages
            val validStorages = validIdsByType["storage"] ?: emptyList()
            db.storageDao().getAllStorages().first().forEach { local ->
                if (shouldDelete(local.id, validStorages)) db.storageDao().deleteStorage(local)
            }
            // Shops
            val validShops = validIdsByType["shop"] ?: emptyList()
            db.shopDao().getAllShops().first().forEach { local ->
                if (shouldDelete(local.id, validShops)) db.shopDao().deleteShop(local)
            }
            // Domiciles
            val validDomiciles = validIdsByType["domicile"] ?: emptyList()
            db.domicileDao().getAllDomiciles().first().forEach { local ->
                if (shouldDelete(local.id, validDomiciles)) db.domicileDao().deleteDomicile(local)
            }
            // Units
            val validUnits = validIdsByType["unit"] ?: emptyList()
            db.unitDao().getAllUnits().first().forEach { local ->
                if (shouldDelete(local.id, validUnits)) db.unitDao().deleteUnit(local)
            }
            // Shopping
            val validShopping = validIdsByType["shopping"] ?: emptyList()
            db.shoppingDao().getShoppingList().first().forEach { local ->
                if (shouldDelete(local.id, validShopping)) db.shoppingDao().deleteShoppingItem(local)
            }
        }
    }

    fun syncItem(entity: ItemEntity, action: String = "put") {
        enqueueMessage(SyncMessage("item", action, json.encodeToString(entity), deviceId), entity.id)
    }

    fun syncStorage(entity: StorageEntity, action: String = "put") {
        enqueueMessage(SyncMessage("storage", action, json.encodeToString(entity), deviceId), entity.id)
    }

    fun syncShop(entity: ShopEntity, action: String = "put") {
        enqueueMessage(SyncMessage("shop", action, json.encodeToString(entity), deviceId), entity.id)
    }

    fun syncDomicile(entity: DomicileEntity, action: String = "put") {
        enqueueMessage(SyncMessage("domicile", action, json.encodeToString(entity), deviceId), entity.id)
    }

    fun syncUnit(entity: UnitEntity, action: String = "put") {
        enqueueMessage(SyncMessage("unit", action, json.encodeToString(entity), deviceId), entity.id)
    }

    fun syncShopping(entity: ShoppingEntity, action: String = "put") {
        enqueueMessage(SyncMessage("shopping", action, json.encodeToString(entity), deviceId), entity.id)
    }

    fun syncPrefs(entity: PreferenceEntity) {
        enqueueMessage(SyncMessage("preferences", "put", json.encodeToString(entity), deviceId), null)
    }

    private fun enqueueMessage(message: SyncMessage, entityId: String?) {
        // Marqué « en attente » de façon synchrone, avant que le catalogue serveur
        // ne puisse arriver entre-temps.
        entityId?.let { pendingIds.add(it) }
        scope.launch {
            outgoingChannel.send(Outgoing(message, entityId))
        }
    }

    /**
     * Arrête la synchro (déconnexion, changement de foyer). Le client HTTP et le scope
     * restent utilisables : [startSync] peut être rappelée ensuite. Les messages en
     * attente sont jetés, car ils concernaient l'ancien salon.
     */
    @Synchronized
    fun stopSync() {
        syncJob?.cancel()
        syncJob = null
        while (outgoingChannel.tryReceive().isSuccess) { /* vider la file */ }
        pendingIds.clear()
    }
}
