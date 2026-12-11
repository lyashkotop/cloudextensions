package com.cloudextensions.sites
import com.cloudextensions.russian.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
class TubeBDSMProvider: RussianProvider(SiteSpec(
 id="TubeBDSM",title="TubeBDSM",origin="https://www.tubebdsm.com",cards=".card.sub:has(img)",link="a.item-link[href]",titleSelector=".item-title,.title,h2,h3",titleLanguage="ru",searchMode="get",
 searchContainer="#content .content-block:has(> .cards-container)",
 sections=listOf(Section("New videos","/new"),Section("Popular videos","/popular"),Section("Top rated videos","/rating"))
)){
 override var lang="en"
 override val requiresListingReview = true
 override suspend fun searchRequest(term: String): PageRequest =
     PageRequest(mainUrl.toHttpUrl().newBuilder().encodedPath("/search/a/")
         .addPathSegment(term).build().toString())

 private fun searchTerm(route: PageRequest): String? {
  val path = route.url.toHttpUrlOrNull()?.pathSegments?.dropLastWhile(String::isEmpty) ?: return null
  return path.getOrNull(2)?.takeIf { path.size == 3 && path[0] == "search" && path[1] == "a" }
 }

 override fun isSearchResult(document: Document, route: PageRequest): Boolean {
  val actual = document.baseUri().toHttpUrlOrNull() ?: return false
  val requested = route.url.toHttpUrlOrNull() ?: return false
  if ("search" !in actual.pathSegments) {
   if (reuseCategoryRedirect(route, document)) return true
   val actualPath = actual.encodedPath.trimEnd('/')
   return actual.host == requested.host && "category" in requested.pathSegments &&
    actualPath == requested.encodedPath.trimEnd('/') &&
    document.selectFirst("h1.content-header-title > span") != null
  }
  val heading = document.selectFirst("h1.content-header-title") ?: return false
  val label = heading.selectFirst("span")?.text()
  if (label.equals("Popular videos", ignoreCase = true) || label.equals("Популярные видео", ignoreCase = true)) return false
  val count = heading.select("span").last()?.text()
  return count?.replace(Regex("[^0-9]"), "")?.toLongOrNull()?.let { it > 0 } == true
 }
 override fun acceptsCategoryRedirect(route: PageRequest, document: Document): Boolean {
  if (searchTerm(route).isNullOrBlank()) return false
  val actual = document.baseUri().toHttpUrlOrNull() ?: return false
  val parts = actual.pathSegments.filter(String::isNotBlank)
  val category = parts.getOrNull(parts.lastIndex - 1)
  return category == "category" && document.selectFirst("h1.content-header-title > span") != null
 }
 override fun reuseCategoryRedirect(route: PageRequest, document: Document): Boolean {
  if (!acceptsCategoryRedirect(route, document)) return false
  val requested = route.url.toHttpUrlOrNull() ?: return false
  val actual = document.baseUri().toHttpUrlOrNull() ?: return false
  val query = searchTerm(route)?.trim()?.replace(Regex("\\s+"), "-") ?: return false
  return actual.host == requested.host && actual.pathSegments.lastOrNull { it.isNotBlank() }.equals(query, true)
 }
 private fun russian(request: PageRequest) =
  request.copy(headers = request.headers + ("Accept-Language" to Network.RUSSIAN_LANGUAGE))
 private fun canonicalPartnerRequest(request: PageRequest): PageRequest {
  val target = Metadata.tubeOutboundDestination(request.url) ?: request.url.toHttpUrlOrNull()
  if (target?.host?.removePrefix("www.") != "fhgte.com" ||
      !target.encodedPath.matches(Regex("^/videos/[A-Za-z0-9]+/?$"))) return request
  // This public tracking domain redirects to the same video at the publisher's canonical host.
  return request.copy(url = target.newBuilder().scheme("https").host("faphouse.com").build().toString())
 }
 override suspend fun page(request:PageRequest):org.jsoup.nodes.Document {
  val address = request.url.toHttpUrl()
  val localized = if (address.host == mainUrl.toHttpUrl().host && "search" in address.pathSegments) {
   request.copy(headers = request.headers + ("Accept-Language" to "en-US,en;q=0.9"))
  } else russian(request)
  val document=super.page(canonicalPartnerRequest(localized))
  return RequestLimits.optional(4500){AbxxxMetadata.enrich(document, includeRelated = false)} ?: document
 }
 private val interceptors=java.util.Collections.synchronizedMap(object:LinkedHashMap<String,Interceptor>(128,.75f,true){override fun removeEldestEntry(e:MutableMap.MutableEntry<String,Interceptor>?)=size>128})
 private fun native(url:String):MainAPI? = try {
  val host=URI(url).host.orEmpty().removePrefix("www.")
  if(host==URI(mainUrl).host.orEmpty().removePrefix("www."))null else {
   val api=APIHolder.getApiFromUrlNull(url) ?: APIHolder.getApiFromUrlNull(url.replace("://www.","://")) ?: APIHolder.getApiFromUrlNull(url.replaceFirst("://","://www."))
   api?.takeIf{URI(it.mainUrl).host.orEmpty().removePrefix("www.")==host}
  }
 }catch(_:Exception){null}catch(_:LinkageError){null}
 private fun requirePublicVideo(document: Document) {
  if (document.attr("data-partner-video-unavailable") == "true") {
   throw ErrorLoadingException("Видео удалено или недоступно")
  }
  if (PartnerPlayers.requiresPaidAccess(document)) {
   throw ErrorLoadingException("FapHouse ограничил доступ к полной версии видео")
  }
 }
 override fun readMetadata(document: Document): VideoDetail {
  requirePublicVideo(document)
  return AggregatorPages.detail(document, spec)
 }
 override suspend fun load(url:String):LoadResponse = coroutineScope {
  val page = super.page(russian(canonicalPartnerRequest(PageRequest(url))))
  val enrichment = async { RequestLimits.optional(2100) { AbxxxMetadata.enrich(page, includeRelated = true) } }
  val target = native(page.baseUri())
  val available = readMetadata(page)
  val needsDetails = available.tags.isEmpty() || available.description.isBlank() ||
   available.duration.isBlank() || AggregatorPages.related(page, spec).isEmpty()
  val partner = if (target == null || !needsDetails) null else async {
   try { withTimeoutOrNull(1600) { target.load(page.baseUri()) } }
   catch(e:CancellationException){throw e}
   catch(e:ErrorLoadingException){if(Regex("(?iu)скрыто фильтром|hidden by category filter|приватн|private video").containsMatchIn(e.message.orEmpty()))throw e else null}
   catch(_:Exception){null}
   catch(_:LinkageError){null}
  }
  var document = enrichment.await() ?: page
  val listingTitle = Metadata.title(url, emptyList(), language = spec.titleLanguage)
  if (readMetadata(document).title.isBlank() && Metadata.usableDetailTitle(listingTitle)) {
   document = document.clone().also { it.body().prependElement("h1").text(listingTitle) }
  }
  val listingPoster=Metadata.savedPoster(url)
  val result=loadDocument(url, document)
  available.poster?.takeIf { it.toHttpUrlOrNull()?.host == "i.analdin.com" }?.let {
   result.posterUrl = it
   Metadata.rememberPoster(url, it)
  }
  val extra=partner?.await()
  if(extra!=null){
   if(result.plot.isNullOrBlank())result.plot=Metadata.description(extra.plot,result.name)
   result.tags=(result.tags.orEmpty()+extra.tags.orEmpty()).distinctBy{it.lowercase()}
   if(result.duration==null)result.duration=extra.duration
   if(result.recommendations.isNullOrEmpty())result.recommendations=extra.recommendations
  }
  val fromListing=URI(url).host==URI(mainUrl).host && listingPoster!=null && result.posterUrl==listingPoster &&
   result.posterUrl?.toHttpUrlOrNull()?.host != "i.analdin.com"
  if(result is MovieLoadResponse)result.posterHeaders=Network.imageHeaders(result.posterUrl,if(fromListing)mainUrl else document.baseUri())
  result
 }
 override suspend fun loadLinks(data:String,isCasting:Boolean,subtitleCallback:(SubtitleFile)->Unit,callback:(ExtractorLink)->Unit):Boolean {
  val request = russian(canonicalPartnerRequest(PageRequest(data)))
  val document = page(request)
  requirePublicVideo(document)
  if (URI(document.baseUri()).host?.removePrefix("www.") == "pawg.porn") {
   val stream = pawgStream(document) ?: return false
   callback(newExtractorLink(name, name, stream, ExtractorLinkType.M3U8) {
    referer = document.baseUri()
    headers = Network.headers(referer)
   })
   return true
  }
  val target = native(document.baseUri())
  if (target != null) {
   val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
   try {
    withTimeoutOrNull(12_000) {
     target.loadLinks(document.baseUri(), isCasting, subtitleCallback, links::add)
    }
   } catch (e: CancellationException) {
    throw e
   } catch (_: Exception) {
   } catch (_: LinkageError) {
   }
   val playable = coroutineScope {
    links.distinctBy { it.url }.map { link ->
     async {
      val interceptor = try {
       target.getVideoInterceptor(link)
      } catch (e: CancellationException) {
       throw e
      } catch (_: Exception) {
       null
      } catch (_: LinkageError) {
       null
      }
      if (interceptor != null) {
       interceptors[link.url] = interceptor
       link
      } else {
       link.takeIf { Playback.checkDirectLink(it) != false }
      }
     }
    }.awaitAll().filterNotNull()
   }
   if (playable.isNotEmpty()) {
    playable.forEach(callback)
    return true
   }
  }
  return Playback.confirmedLinks(name, mainUrl, request.url, subtitleCallback, callback, page = document)
 }
 private fun pawgStream(page: Document): String? =
  page.select("#video .video-player-container video[src], #video .video-player-container video source[src]")
   .asSequence().mapNotNull { it.absUrl("src").toHttpUrlOrNull() }
   .firstOrNull {
    it.isHttps && it.host == "pawg.adultvideocdn.com" &&
     it.encodedPath.startsWith("/videos/") && it.encodedPath.endsWith(".m3u8", ignoreCase = true)
   }?.toString()
 override fun getVideoInterceptor(extractorLink:ExtractorLink):Interceptor? = interceptors[extractorLink.url]
 override suspend fun related(document:org.jsoup.nodes.Document,detail:VideoDetail,url:String):List<com.lagradost.cloudstream3.SearchResponse> {
  val cards=AggregatorPages.related(document,spec)
  if(cards.isEmpty())return super.related(document,detail,url)
  return cards.map { card ->
   newMovieSearchResponse(card.title, card.url, TvType.NSFW) {
    posterUrl = card.poster
    posterHeaders = Network.imageHeaders(card.poster, document.baseUri())
   }
  }
 }
}
