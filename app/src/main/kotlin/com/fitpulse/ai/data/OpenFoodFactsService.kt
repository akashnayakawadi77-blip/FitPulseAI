package com.fitpulse.ai.data

import com.fitpulse.ai.data.model.MealScanResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class WorldwideNutritionFact(
    val name: String,
    val brand: String = "",
    val caloriesPer100g: Int,
    val proteinPer100g: Double,
    val carbsPer100g: Double,
    val fatPer100g: Double,
    val fiberPer100g: Double? = null,
    val sugarPer100g: Double? = null,
    val servingSize: String = "100g"
)

object OpenFoodFactsService {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Searches the OpenFoodFacts worldwide database for any food, ingredient, or packaged product.
     */
    suspend fun searchWorldwideNutrition(query: String, limit: Int = 3): List<WorldwideNutritionFact> =
        withContext(Dispatchers.IO) {
            val cleanQuery = query.trim()
            if (cleanQuery.length < 2) return@withContext emptyList()

            val encoded = URLEncoder.encode(cleanQuery, "UTF-8")
            val url =
                "https://world.openfoodfacts.org/cgi/search.pl?search_terms=$encoded&search_simple=1&action=process&json=1&page_size=$limit&fields=product_name,brands,nutriments,serving_size"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "FitPanda-Gloria-Dietitian/3.2.0")
                .build()

            return@withContext try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext emptyList()
                    val body = response.body?.string() ?: return@withContext emptyList()
                    val root = json.parseToJsonElement(body).jsonObject
                    val products = root["products"]?.jsonArray ?: return@withContext emptyList()

                    products.mapNotNull { el ->
                        val obj = el.jsonObject
                        val name = obj["product_name"]?.jsonPrimitive?.content?.trim()
                            ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val nutriments = obj["nutriments"]?.jsonObject ?: return@mapNotNull null
                        val kcal = nutriments["energy-kcal_100g"]?.jsonPrimitive?.doubleOrNull?.roundToInt()
                            ?: nutriments["energy-kcal"]?.jsonPrimitive?.doubleOrNull?.roundToInt()
                            ?: return@mapNotNull null
                        val protein = nutriments["proteins_100g"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                        val carbs = nutriments["carbohydrates_100g"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                        val fat = nutriments["fat_100g"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                        val fiber = nutriments["fiber_100g"]?.jsonPrimitive?.doubleOrNull
                        val sugar = nutriments["sugars_100g"]?.jsonPrimitive?.doubleOrNull
                        val brand = obj["brands"]?.jsonPrimitive?.content?.trim().orEmpty()
                        val serving = obj["serving_size"]?.jsonPrimitive?.content?.trim()
                            ?.takeIf { it.isNotBlank() } ?: "100g"

                        WorldwideNutritionFact(
                            name = name,
                            brand = brand,
                            caloriesPer100g = kcal,
                            proteinPer100g = protein,
                            carbsPer100g = carbs,
                            fatPer100g = fat,
                            fiberPer100g = fiber,
                            sugarPer100g = sugar,
                            servingSize = serving
                        )
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                emptyList()
            }
        }

    suspend fun lookupBarcode(barcode: String): MealScanResult? = withContext(Dispatchers.IO) {
        val cleanCode = barcode.trim()
        if (cleanCode.isBlank()) return@withContext null

        val url = "https://world.openfoodfacts.org/api/v2/product/$cleanCode.json"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "FitPanda-Android/3.2.0")
            .build()

        return@withContext try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string() ?: return@withContext null
                val root = json.parseToJsonElement(body).jsonObject
                val status = root["status"]?.jsonPrimitive?.intOrNull ?: 0
                if (status != 1) return@withContext null

                val product = root["product"]?.jsonObject ?: return@withContext null
                val name = product["product_name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: product["generic_name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: "Packaged Food ($cleanCode)"
                val nutriments = product["nutriments"]?.jsonObject

                val kcal = nutriments?.get("energy-kcal_100g")?.jsonPrimitive?.doubleOrNull?.roundToInt()
                    ?: nutriments?.get("energy-kcal")?.jsonPrimitive?.doubleOrNull?.roundToInt()
                    ?: 200
                val protein = nutriments?.get("proteins_100g")?.jsonPrimitive?.doubleOrNull?.roundToInt() ?: 8
                val carbs = nutriments?.get("carbohydrates_100g")?.jsonPrimitive?.doubleOrNull?.roundToInt() ?: 25
                val fat = nutriments?.get("fat_100g")?.jsonPrimitive?.doubleOrNull?.roundToInt() ?: 7
                val servingSize = product["serving_size"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "100g"

                MealScanResult(
                    name = name,
                    calories = kcal,
                    proteinGrams = protein,
                    carbsGrams = carbs,
                    fatGrams = fat,
                    servingDesc = "Per $servingSize (Barcode: $cleanCode)",
                    note = "Fetched from OpenFoodFacts",
                    usedGeminiVision = false
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
