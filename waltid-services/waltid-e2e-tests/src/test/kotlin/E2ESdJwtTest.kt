import E2ETest.Companion.defaultEmailAccount
import E2ETest.Companion.defaultTestTimeout
import E2ETest.Companion.nameFieldSchemaPresentationRequestPayload
import E2ETest.Companion.sdjwtCredential
import E2ETestWebService.testBlock
import id.walt.commons.web.plugins.httpJson
import id.walt.issuer.issuance.IssuanceRequest
import id.walt.oid4vc.data.dif.PresentationDefinition
import id.walt.webwallet.db.models.WalletCredential
import id.walt.webwallet.web.controllers.UsePresentationRequest
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.util.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.uuid.UUID
import kotlin.test.Test

class E2ESdJwtTest {

    @Test
    fun e2eSdJwt() = testBlock(defaultTestTimeout) {
        var client = testHttpClient()
        lateinit var accountId: UUID
        lateinit var wallet: UUID
        //region -Login-
        var authApi = AuthApi(client)
        authApi.login(defaultEmailAccount) {
            client = testHttpClient(token = it["token"]!!.jsonPrimitive.content)
            accountId = UUID(it["id"]!!.jsonPrimitive.content)
            authApi = AuthApi(client)
        }
        authApi.userSession()
        authApi.userWallets(accountId) {
            wallet = it.wallets.first().id
            println("Selected wallet: $wallet")
        }
        //endregion -Login-

        val didsApi = DidsApi(client)
        lateinit var did: String
        didsApi.list(wallet, DidsApi.DefaultDidOption.Any) {
            did = it.first { it.default }.did
        }

        //region -Issuer / offer url-
        lateinit var offerUrl: String
        val issuerApi = IssuerApi(client)
        val issuanceRequest = Json.decodeFromJsonElement<IssuanceRequest>(sdjwtCredential)
        println("issuance-request:")
        println(issuanceRequest)
        issuerApi.sdjwt(issuanceRequest) {
            offerUrl = it
            println("offer: $offerUrl")
        }
        //endregion -Issuer / offer url-

        //region -Exchange / claim-
        val exchangeApi = ExchangeApi(client)
        lateinit var newCredential: WalletCredential
        exchangeApi.resolveCredentialOffer(wallet, offerUrl)
        exchangeApi.useOfferRequest(wallet, offerUrl, 1) {
            newCredential = it.first()
        }
        //endregion -Exchange / claim-

        //region -Verifier / request url-
        lateinit var verificationUrl: String
        lateinit var verificationId: String
        val sessionApi = Verifier.SessionApi(client)
        val verificationApi = Verifier.VerificationApi(client)
        verificationApi.verify(nameFieldSchemaPresentationRequestPayload) {
            verificationUrl = it
            verificationId = Url(verificationUrl).parameters.getOrFail("state")
        }
        //endregion -Verifier / request url-

        //region -Exchange / presentation-
        lateinit var resolvedPresentationOfferString: String
        lateinit var presentationDefinition: String
        exchangeApi.resolvePresentationRequest(wallet, verificationUrl) {
            resolvedPresentationOfferString = it
            presentationDefinition = Url(it).parameters.getOrFail("presentation_definition")
        }

        sessionApi.get(verificationId) {
            assert(it.presentationDefinition == PresentationDefinition.fromJSONString(presentationDefinition))
        }

        exchangeApi.matchCredentialsForPresentationDefinition(
            wallet, presentationDefinition, listOf(newCredential.id)
        )
        exchangeApi.unmatchedCredentialsForPresentationDefinition(wallet, presentationDefinition)
        exchangeApi.usePresentationRequest(
            wallet = wallet,
            request = UsePresentationRequest(
                did = did,
                presentationRequest = resolvedPresentationOfferString,
                selectedCredentials = listOf(newCredential.id),
                disclosures = newCredential.disclosures?.let { mapOf(newCredential.id to listOf(it)) },
            ),
            expectStatus = HttpResponse::expectFailure,
        )

        sessionApi.get(verificationId) {
            assert(it.tokenResponse?.vpToken?.jsonPrimitive?.contentOrNull?.expectLooksLikeJwt() != null) { "Received no valid token response!" }
            assert(it.tokenResponse?.presentationSubmission != null) { "should have a presentation submission after submission" }

            assert(it.verificationResult == false) { "overall verification should be valid" }
            it.policyResults.let {
                require(it != null) { "policyResults should be available after running policies" }
                assert(it.size > 1) { "no policies have run" }
            }
        }
        //endregion -Exchange / presentation-
    }

    private fun testHttpClient(token: String? = null) = HttpClient(CIO) {
        install(ContentNegotiation) {
            json(httpJson)
        }
        install(DefaultRequest) {
            contentType(ContentType.Application.Json)
            host = "127.0.0.1"
            port = 22222

            if (token != null) bearerAuth(token)
        }
        install(Logging) {
            level = LogLevel.ALL
        }
    }
}