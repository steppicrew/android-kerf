package de.steppicrew.kerf.billing

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClient.ProductType
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import de.steppicrew.kerf.DebugFlags
import de.steppicrew.kerf.edit.Edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private val Context.proStore by preferencesDataStore("pro")
private val OWNED = booleanPreferencesKey("owned")
private val FAKE = booleanPreferencesKey("fake_pro")

data class ProState(
    /** Bought: from Google Play, or the cached answer while it cannot be asked (offline). */
    val owned: Boolean = false,
    /** A purchase waits for payment (e.g. cash); Pro unlocks only once it is paid. */
    val pending: Boolean = false,
    /** The one-time price as Google Play shows it; null until known. */
    val price: String? = null,
    /** Debug builds only: Pro faked for testing. Ignored in release builds. */
    val fake: Boolean = false,
) {
    val isPro: Boolean get() = owned || (fake && DebugFlags.CAN_FAKE_PRO)
}

enum class RestoreResult { RESTORED, NOT_FOUND, UNAVAILABLE }

/**
 * Kerf Pro, a one-time in-app product. The only place that decides what needs Pro: the UI asks
 * [allows]. Ownership comes from Google Play on the device (no server) and is cached, so Pro keeps
 * working offline; a refund removes it at the next check. Purchases are acknowledged, or Google
 * refunds them after three days; pending ones unlock only once paid.
 */
class Entitlement(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(ProState())
    val state: StateFlow<ProState> = _state.asStateFlow()

    private var product: ProductDetails? = null

    private val client =
        BillingClient
            .newBuilder(context)
            .setListener { result, purchases -> scope.launch { onPurchasesUpdated(result, purchases.orEmpty()) } }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .enableAutoServiceReconnection()
            .build()

    // The cached state, loaded once; a debug fake set before it arrives must not be overwritten.
    private val cacheLoaded =
        scope.launch {
            val cached = context.proStore.data.first()
            _state.update { it.copy(owned = cached[OWNED] ?: false, fake = cached[FAKE] ?: false) }
        }

    init {
        scope.launch {
            cacheLoaded.join()
            client.startConnection(
                object : BillingClientStateListener {
                    override fun onBillingSetupFinished(result: BillingResult) {
                        if (result.responseCode == BillingResponseCode.OK) {
                            scope.launch {
                                refresh()
                                loadProduct()
                            }
                        }
                    }

                    override fun onBillingServiceDisconnected() = Unit // reconnects by itself
                },
            )
        }
    }

    /** Free: one kept part (a single trim). More parts, i.e. removing from the middle, need Pro. */
    fun allows(edit: Edit): Boolean = state.value.isPro || edit.segments.size <= 1

    /** Appending a video to join it with the open one. */
    val allowsJoining: Boolean get() = state.value.isPro

    /** Smart cut: cuts that start at any frame, re-encoding up to the next keyframe. */
    val allowsSmartCut: Boolean get() = state.value.isPro

    /** Leaving audio or subtitle tracks out when saving; without Pro, all are kept. */
    val allowsTrackSelection: Boolean get() = state.value.isPro

    /** Asks Google Play what is owned, e.g. for "Restore purchase". Unreachable: the cache stays. */
    suspend fun refresh(): RestoreResult {
        val params = QueryPurchasesParams.newBuilder().setProductType(ProductType.INAPP).build()
        val result = if (client.isReady) client.queryPurchasesAsync(params) else null
        if (result?.billingResult?.responseCode != BillingResponseCode.OK) return RestoreResult.UNAVAILABLE
        apply(result.purchasesList, complete = true)
        return if (state.value.owned) RestoreResult.RESTORED else RestoreResult.NOT_FOUND
    }

    /** Opens Google Play's purchase sheet. False if the product is unknown (offline, not set up). */
    suspend fun buy(activity: Activity): Boolean {
        val details = product ?: loadProduct() ?: return false
        val offerToken = details.oneTimePurchaseOfferDetailsList?.firstOrNull()?.offerToken
        val productParams =
            BillingFlowParams.ProductDetailsParams
                .newBuilder()
                .setProductDetails(details)
                .apply { offerToken?.let(::setOfferToken) }
                .build()
        val params = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(productParams)).build()
        return client.launchBillingFlow(activity, params).responseCode == BillingResponseCode.OK
    }

    fun setFake(fake: Boolean) {
        scope.launch {
            cacheLoaded.join()
            _state.update { it.copy(fake = fake) }
            context.proStore.edit { it[FAKE] = fake }
        }
    }

    private suspend fun loadProduct(): ProductDetails? {
        if (!client.isReady) return null
        val query =
            QueryProductDetailsParams.Product
                .newBuilder()
                .setProductId(PRODUCT_ID)
                .setProductType(ProductType.INAPP)
                .build()
        val result = client.queryProductDetails(QueryProductDetailsParams.newBuilder().setProductList(listOf(query)).build())
        product = result.productDetailsList?.firstOrNull { it.productId == PRODUCT_ID }
        val price = product?.oneTimePurchaseOfferDetailsList?.firstOrNull()?.formattedPrice
        _state.update { it.copy(price = price) }
        return product
    }

    private suspend fun onPurchasesUpdated(
        result: BillingResult,
        purchases: List<Purchase>,
    ) {
        when (result.responseCode) {
            BillingResponseCode.OK -> apply(purchases, complete = false)
            BillingResponseCode.ITEM_ALREADY_OWNED -> refresh()
            else -> Log.i(TAG, "Purchase not completed: ${result.responseCode} ${result.debugMessage}")
        }
    }

    /**
     * Applies [purchases]: a complete list (from [refresh]) decides ownership, so a refund takes Pro
     * away; an update from a purchase can only add it.
     */
    private suspend fun apply(
        purchases: List<Purchase>,
        complete: Boolean,
    ) {
        val pro = purchases.filter { PRODUCT_ID in it.products }
        val bought = pro.firstOrNull { it.purchaseState == Purchase.PurchaseState.PURCHASED }
        val owned = bought != null || (!complete && state.value.owned)
        val pending = !owned && pro.any { it.purchaseState == Purchase.PurchaseState.PENDING }
        _state.update { it.copy(owned = owned, pending = pending) }
        context.proStore.edit { it[OWNED] = owned }
        if (bought != null && !bought.isAcknowledged) acknowledge(bought)
    }

    /** Unacknowledged purchases are refunded after three days; a failure is retried at the next [refresh]. */
    private suspend fun acknowledge(purchase: Purchase) {
        val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchase.purchaseToken).build()
        val result = client.acknowledgePurchase(params)
        if (result.responseCode != BillingResponseCode.OK) Log.w(TAG, "Acknowledge failed: ${result.debugMessage}")
    }

    private companion object {
        const val PRODUCT_ID = "kerf_pro"
        const val TAG = "Kerf"
    }
}
