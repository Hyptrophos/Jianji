package com.jianji.ledger

import com.jianji.ledger.data.BillImportException
import com.jianji.ledger.data.BillImportFormat
import com.jianji.ledger.data.BillImportParser
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.data.XlsxSheetReader
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BillImportParserTest {

    private val gb18030 = Charset.forName("GB18030")
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

    @Test
    fun parsesWeChatCsvWithPreambleAndFiltersFailedRows() {
        val csv = buildString {
            append('\uFEFF')
            append("微信支付账单明细,,,,,,,,,\n")
            append("昵称：[测试用户],,,,,,,,,\n")
            append("起始时间：[2026-03-01 00:00:00] 终止时间：[2026-03-31 23:59:59],,,,,,,,,\n")
            repeat(13) { idx -> append("统计行$idx,,,,,,,,,\n") }
            append("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n")
            append("2026-03-09 08:30:12,商户消费,瑞幸咖啡,生椰拿铁,支出,¥18.50,招商银行储蓄卡(1234),支付成功,4200001,M001,/\n")
            append("2026-03-09 12:15:00,微信红包,张三,/,收入,¥50.00,/,已存入零钱,4200002,/,\n")
            append("2026-03-09 14:00:00,零钱提现,零钱,/,/,¥100.00,零钱,已到账,4200003,/,/\n")
            append("2026-03-09 15:00:00,商户消费,失败商户,测试,支出,¥9.90,零钱,支付失败,4200004,/,/\n")
            append("2026-03-09 16:00:00,商户消费,关闭商户,测试,支出,¥19.90,零钱,交易关闭,4200005,/,/\n")
        }

        val result = BillImportParser.importBytes(csv.toByteArray(Charsets.UTF_8), "微信支付账单.csv")
        assertEquals(BillImportFormat.WECHAT_BILL, result.format)
        assertEquals(2, result.skippedInvalidStatus)
        assertEquals(3, result.records.size)

        val r0 = result.records[0]
        assertEquals(TransactionType.EXPENSE, r0.type)
        assertEquals(1850L, r0.amountCents)
        assertEquals("瑞幸咖啡", r0.merchant)
        assertEquals("餐饮", r0.categoryName)
        assertEquals("生椰拿铁", r0.note)
        assertEquals("招商银行储蓄卡(1234)", r0.paymentAccount)
        assertEquals(CaptureSource.WECHAT_IMPORT, r0.source)
        assertEquals("WX:4200001", r0.rawSnippet)
        assertFalse(r0.excludeFromBudget)

        val r1 = result.records[1]
        assertEquals(TransactionType.INCOME, r1.type)
        assertEquals(5000L, r1.amountCents)
        assertEquals("张三", r1.merchant)
        assertEquals("红包", r1.categoryName)
        assertEquals("", r1.paymentAccount)

        val r2 = result.records[2]
        assertEquals(TransactionType.OTHER, r2.type)
        assertEquals(10000L, r2.amountCents)
        assertEquals("卡内互转", r2.categoryName)
        assertTrue(r2.excludeFromBudget)
    }

    @Test
    fun parsesWeChatXlsxWithRichSharedStringsSparseColumnsInlineStrAndExcelDate() {
        val xlsxBytes = buildSampleWeChatXlsx()
        val result = BillImportParser.importBytes(xlsxBytes, "微信支付账单(20260301-20260331).xlsx")

        assertEquals(BillImportFormat.WECHAT_BILL, result.format)
        assertEquals(1, result.skippedInvalidStatus)
        assertEquals(2, result.records.size)

        val r0 = result.records[0]
        assertEquals(TransactionType.EXPENSE, r0.type)
        assertEquals(3500L, r0.amountCents)
        assertEquals("星巴克", r0.merchant)
        assertEquals("餐饮", r0.categoryName)
        assertEquals("美式咖啡", r0.note)
        assertEquals("零钱", r0.paymentAccount)
        assertEquals(CaptureSource.WECHAT_IMPORT, r0.source)
        assertEquals("WX:WX9001", r0.rawSnippet)

        val r1 = result.records[1]
        assertEquals(TransactionType.INCOME, r1.type)
        assertEquals(20000L, r1.amountCents)
        assertEquals("李四", r1.merchant)
        assertEquals("转账", r1.categoryName)
        // Excel serial 46090.5 -> 2026-03-09 12:00:00
        assertEquals(fmt.parse("2026-03-09 12:00:00")!!.time, r1.timestampMs)
    }

    @Test
    fun parsesAlipayNewCsvEncodedInGb18030() {
        val csv = buildString {
            append("支付宝（中国）网络技术有限公司 电子客户回单\n")
            repeat(23) { idx -> append("说明行$idx\n") }
            append("交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n")
            append("2026-03-10 09:15:20,餐饮美食,麦当劳,mcd@pay,麦辣鸡腿堡套餐,支出,32.50,余额宝,交易成功,202603100001,M1001,\n")
            append("2026-03-10 10:00:00,投资理财,天弘基金,/,余额宝收益,收入,1.28,余额宝,交易成功,202603100002,/,\n")
            append("2026-03-10 11:00:00,投资理财,蚂蚁财富,/,余额宝转入,不计收支,500.00,招商银行储蓄卡(1234),交易成功,202603100003,/,\n")
            append("2026-03-10 12:00:00,日用百货,淘宝卖家,/,测试订单,支出,99.00,花呗,交易关闭,202603100004,/,\n")
        }

        val result = BillImportParser.importBytes(csv.toByteArray(gb18030), "alipay_record_202603.csv")
        assertEquals(BillImportFormat.ALIPAY_NEW, result.format)
        assertEquals(1, result.skippedInvalidStatus)
        assertEquals(3, result.records.size)

        val r0 = result.records[0]
        assertEquals(TransactionType.EXPENSE, r0.type)
        assertEquals(3250L, r0.amountCents)
        assertEquals("餐饮", r0.categoryName)
        assertEquals("麦当劳", r0.merchant)
        assertEquals("麦辣鸡腿堡套餐", r0.note)
        assertEquals(CaptureSource.ALIPAY_IMPORT, r0.source)
        assertEquals("ALI:202603100001", r0.rawSnippet)

        val r1 = result.records[1]
        assertEquals(TransactionType.INCOME, r1.type)
        assertEquals(128L, r1.amountCents)
        assertEquals("理财", r1.categoryName)

        val r2 = result.records[2]
        assertEquals(TransactionType.OTHER, r2.type)
        assertEquals(50000L, r2.amountCents)
        assertEquals("卡内互转", r2.categoryName)
        assertTrue(r2.excludeFromBudget)
    }

    @Test
    fun parsesAlipayClassicCsvInGb18030WithTrailingSpacesAndFooter() {
        val csv = buildString {
            append("支付宝交易记录明细查询\n")
            append("账号:[test@example.com]\n")
            append("起始日期:[2026-03-01] 终止日期:[2026-03-31]\n")
            append("---------------------------------\n")
            append("交易号                  ,商家订单号               ,交易创建时间              ,付款时间                ,最近修改时间              ,交易来源地     ,类型              ,交易对方            ,商品名称                ,金额（元）   ,收/支     ,交易状态    ,服务费（元）   ,成功退款（元）  ,备注                  ,资金状态     ,\n")
            append("202603110001\t,S01\t,2026-03-11 08:00:00 ,2026-03-11 08:01:10 ,2026-03-11 08:01:10 ,淘宝 ,即时到账 ,优衣库旗舰店 ,基础款T恤 ,79.00 ,支出 ,交易成功 ,0.00 ,0.00 , ,已支出 ,\n")
            append("202603110002\t,S02\t,2026-03-11 09:00:00 ,                    ,2026-03-11 09:05:00 ,支付宝 ,转账 ,公司报销 ,差旅报销 ,300.00 ,收入 ,交易成功 ,0.00 ,0.00 ,三月差旅 ,已收入 ,\n")
            append("------------------------------------------------------------------------------------\n")
            append("共2笔记录\n")
        }

        val result = BillImportParser.importBytes(csv.toByteArray(gb18030), "alipay_classic.csv")
        assertEquals(BillImportFormat.ALIPAY_CLASSIC, result.format)
        assertEquals(2, result.records.size)

        val r0 = result.records[0]
        assertEquals(TransactionType.EXPENSE, r0.type)
        assertEquals(7900L, r0.amountCents)
        assertEquals("优衣库旗舰店", r0.merchant)
        assertEquals("购物", r0.categoryName)
        assertEquals("ALI:202603110001", r0.rawSnippet)
        assertEquals(fmt.parse("2026-03-11 08:01:10")!!.time, r0.timestampMs)

        val r1 = result.records[1]
        assertEquals(TransactionType.INCOME, r1.type)
        assertEquals(30000L, r1.amountCents)
        // Empty 付款时间 falls back to 交易创建时间
        assertEquals(fmt.parse("2026-03-11 09:00:00")!!.time, r1.timestampMs)
    }

    @Test
    fun parsesUnencryptedZipContainingAlipayCsvAndWeChatXlsx() {
        val alipayCsv = """
            交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,备注
            2026-03-12 10:00:00,餐饮美食,星巴克,拿铁,支出,30.00,余额,交易成功,ALI100,
        """.trimIndent().toByteArray(gb18030)

        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("__MACOSX/._ignore.csv"))
                zos.write(byteArrayOf(1, 2, 3))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("alipay/账单.csv"))
                zos.write(alipayCsv)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("wechat/微信账单.xlsx"))
                zos.write(buildSampleWeChatXlsx())
                zos.closeEntry()
            }
            baos.toByteArray()
        }

        val result = BillImportParser.importBytes(zipBytes, "bills.zip")
        assertEquals(3, result.records.size)
        assertEquals(CaptureSource.ALIPAY_IMPORT, result.records[0].source)
        assertEquals(CaptureSource.WECHAT_IMPORT, result.records[1].source)
    }

    @Test(expected = BillImportException.FileTooLarge::class)
    fun rejectsZipWithTooManyEntries() {
        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                repeat(XlsxSheetReader.MAX_ARCHIVE_ENTRIES + 1) { index ->
                    zos.putNextEntry(ZipEntry("ignored/$index.txt"))
                    zos.write(byteArrayOf(1))
                    zos.closeEntry()
                }
            }
            baos.toByteArray()
        }
        BillImportParser.importBytes(zipBytes, "many_entries.zip")
    }

    @Test(expected = BillImportException.FileTooLarge::class)
    fun rejectsZipExceedingTotalUncompressedLimit() {
        val zeroChunk = ByteArray(1024 * 1024) // 1 MiB compressible zeros
        val zipBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                repeat(3) { index ->
                    zos.putNextEntry(ZipEntry("ignored/blob_$index.txt"))
                    repeat(18) {
                        zos.write(zeroChunk)
                    }
                    zos.closeEntry()
                }
            }
            baos.toByteArray()
        }
        BillImportParser.importBytes(zipBytes, "bomb.zip")
    }

    @Test(expected = BillImportException.EncryptedZip::class)
    fun rejectsEncryptedZipWithHelpfulException() {
        // Minimal ZIP local file header with general purpose bit 0 set (encrypted)
        val encryptedZip = ByteArray(40)
        encryptedZip[0] = 0x50
        encryptedZip[1] = 0x4B
        encryptedZip[2] = 0x03
        encryptedZip[3] = 0x04
        encryptedZip[6] = 0x01 // encrypted flag bit 0
        encryptedZip[7] = 0x00
        BillImportParser.importBytes(encryptedZip, "微信支付账单(加密).zip")
    }

    @Test
    fun deduplicatesReimportsAndLiveAutoCaptureWithoutCollapsingRapidPurchases() {
        val baseTs = fmt.parse("2026-03-12 12:00:00")!!.time
        val existing = listOf(
            // Previously imported order
            TransactionRecord(
                id = 1L,
                type = TransactionType.EXPENSE,
                amountCents = 1800L,
                categoryName = "餐饮",
                merchant = "瑞幸咖啡",
                source = CaptureSource.WECHAT_IMPORT,
                timestampMs = baseTs - 300_000L,
                rawSnippet = "WX:ORDER_ALREADY"
            ),
            // Live auto-captured Alipay record at 12:00:00
            TransactionRecord(
                id = 2L,
                type = TransactionType.EXPENSE,
                amountCents = 3500L,
                categoryName = "餐饮",
                merchant = "星巴克",
                source = CaptureSource.ALIPAY_ACCESSIBILITY,
                timestampMs = baseTs
            ),
            // Live auto-captured record for a different merchant at exact same timestamp and amount
            TransactionRecord(
                id = 3L,
                type = TransactionType.EXPENSE,
                amountCents = 2500L,
                categoryName = "购物",
                merchant = "全家便利店",
                source = CaptureSource.WECHAT_ACCESSIBILITY,
                timestampMs = baseTs
            )
        )

        val incoming = listOf(
            // 1. Re-imported same order ID -> skip
            TransactionRecord(
                type = TransactionType.EXPENSE,
                amountCents = 1800L,
                categoryName = "餐饮",
                merchant = "瑞幸咖啡",
                source = CaptureSource.WECHAT_IMPORT,
                timestampMs = baseTs - 300_000L,
                rawSnippet = "WX:ORDER_ALREADY"
            ),
            // 2. Same live-captured Starbucks order 4s later -> skip & consume id=2
            TransactionRecord(
                type = TransactionType.EXPENSE,
                amountCents = 3500L,
                categoryName = "餐饮",
                merchant = "星巴克",
                source = CaptureSource.ALIPAY_IMPORT,
                timestampMs = baseTs + 4_000L,
                rawSnippet = "ALI:SB_1"
            ),
            // 3. Second rapid Starbucks order 25s later -> MUST be kept (id=2 already consumed)
            TransactionRecord(
                type = TransactionType.EXPENSE,
                amountCents = 3500L,
                categoryName = "餐饮",
                merchant = "星巴克",
                source = CaptureSource.ALIPAY_IMPORT,
                timestampMs = baseTs + 25_000L,
                rawSnippet = "ALI:SB_2"
            ),
            // 4. Different merchant at same time & 2500 cents -> MUST be kept
            TransactionRecord(
                type = TransactionType.EXPENSE,
                amountCents = 2500L,
                categoryName = "餐饮",
                merchant = "瑞幸咖啡",
                source = CaptureSource.ALIPAY_IMPORT,
                timestampMs = baseTs + 2_000L,
                rawSnippet = "ALI:LUCKIN_1"
            )
        )

        val result = BillImportParser.filterNewRecords(incoming, existing)
        assertEquals(2, result.duplicateCount)
        assertEquals(2, result.toInsert.size)
        assertEquals("ALI:SB_2", result.toInsert[0].rawSnippet)
        assertEquals("ALI:LUCKIN_1", result.toInsert[1].rawSnippet)
    }

    @Test
    fun doesNotDeduplicateExactTimestampSameCategoryDifferentConcreteMerchants() {
        val ts = fmt.parse("2026-03-12 12:00:00")!!.time
        val existing = listOf(
            TransactionRecord(
                id = 99L, type = TransactionType.EXPENSE, amountCents = 3000L,
                categoryName = "餐饮", merchant = "星巴克",
                source = CaptureSource.WECHAT_ACCESSIBILITY, timestampMs = ts
            )
        )
        val incoming = listOf(
            TransactionRecord(
                type = TransactionType.EXPENSE, amountCents = 3000L,
                categoryName = "餐饮", merchant = "麦当劳",
                source = CaptureSource.ALIPAY_IMPORT, timestampMs = ts
            )
        )

        val result = BillImportParser.filterNewRecords(incoming, existing)
        assertEquals(0, result.duplicateCount)
        assertEquals(1, result.toInsert.size)
        assertEquals("麦当劳", result.toInsert.single().merchant)
    }

    @Test
    fun deduplicatesExactTimestampWhenOneSideHasGenericMerchantAndSameCategory() {
        val ts = fmt.parse("2026-03-12 12:00:00")!!.time
        val existing = listOf(
            TransactionRecord(
                id = 100L, type = TransactionType.EXPENSE, amountCents = 3000L,
                categoryName = "餐饮", merchant = "微信支付",
                source = CaptureSource.WECHAT_ACCESSIBILITY, timestampMs = ts
            )
        )
        val incoming = listOf(
            TransactionRecord(
                type = TransactionType.EXPENSE, amountCents = 3000L,
                categoryName = "餐饮", merchant = "星巴克",
                source = CaptureSource.WECHAT_IMPORT, timestampMs = ts
            )
        )

        val result = BillImportParser.filterNewRecords(incoming, existing)
        assertEquals(1, result.duplicateCount)
        assertEquals(0, result.toInsert.size)
    }

    @Test
    fun parsesJianJiCsvWithExcelSingleDigitDateAndImportSourceLabels() {
        val csv = """
            时间,类型,金额(元),分类,商户/摘要,备注,来源,支付账户,不计入预算
            2026/3/9 9:05:12,支出,12.34,餐饮,包子铺,早餐,微信账单导入,零钱,否
            2026-03-09 18:00:00,收入,99.00,退款,淘宝退款,,支付宝账单导入,余额,否
        """.trimIndent()

        val decoded = CsvCodec.decode(csv)
        assertEquals(2, decoded.size)
        assertEquals(1234L, decoded[0].amountCents)
        assertEquals(CaptureSource.WECHAT_IMPORT, decoded[0].source)
        assertEquals(fmt.parse("2026-03-09 09:05:12")!!.time, decoded[0].timestampMs)
        assertEquals(CaptureSource.ALIPAY_IMPORT, decoded[1].source)
    }

    private fun buildSampleWeChatXlsx(): ByteArray {
        val workbookXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                      xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <sheets>
                <sheet name="微信支付账单明细" sheetId="1" r:id="rId1"/>
              </sheets>
            </workbook>
        """.trimIndent()

        val relsXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="/xl/worksheets/sheet1.xml"/>
            </Relationships>
        """.trimIndent()

        val stylesXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="1">
                <numFmt numFmtId="164" formatCode="yyyy/mm/dd hh:mm:ss"/>
              </numFmts>
              <cellXfs count="2">
                <xf numFmtId="0"/>
                <xf numFmtId="164"/>
              </cellXfs>
            </styleSheet>
        """.trimIndent()

        // Include rich text + phonetic <rPh> to confirm phonetic runs are ignored
        val sharedStringsXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="15" uniqueCount="15">
              <si><t>微信支付账单明细</t></si>
              <si><t>交易时间</t></si>
              <si><t>交易类型</t></si>
              <si><t>交易对方</t></si>
              <si><t>商品</t></si>
              <si><t>收/支</t></si>
              <si><t>金额(元)</t></si>
              <si><t>支付方式</t></si>
              <si><t>当前状态</t></si>
              <si><t>交易单号</t></si>
              <si><t>2026-03-09 10:00:00</t></si>
              <si><t>商户消费</t></si>
              <si><r><t>星</t></r><r><t>巴克</t></r><rPh sb="0" eb="1"><t>XING</t></rPh></si>
              <si><t>美式咖啡</t></si>
              <si><t>支付成功</t></si>
            </sst>
        """.trimIndent()

        // Sparse row columns + inlineStr + Excel date serial (46090.5 = 2026-03-09 12:00:00)
        val sheet1Xml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="s"><v>0</v></c></row>
                <row r="17">
                  <c r="A17" t="s"><v>1</v></c>
                  <c r="B17" t="s"><v>2</v></c>
                  <c r="C17" t="s"><v>3</v></c>
                  <c r="D17" t="s"><v>4</v></c>
                  <c r="E17" t="s"><v>5</v></c>
                  <c r="F17" t="s"><v>6</v></c>
                  <c r="G17" t="s"><v>7</v></c>
                  <c r="H17" t="s"><v>8</v></c>
                  <c r="I17" t="s"><v>9</v></c>
                </row>
                <row r="18">
                  <c r="A18" t="s"><v>10</v></c>
                  <c r="B18" t="s"><v>11</v></c>
                  <c r="C18" t="s"><v>12</v></c>
                  <c r="D18" t="s"><v>13</v></c>
                  <c r="E18" t="inlineStr"><is><t>支出</t></is></c>
                  <c r="F18" t="inlineStr"><is><t>¥35.00</t></is></c>
                  <c r="G18" t="inlineStr"><is><t>零钱</t></is></c>
                  <c r="H18" t="s"><v>14</v></c>
                  <c r="I18" t="inlineStr"><is><t>WX9001</t></is></c>
                </row>
                <row r="19">
                  <c r="A19" s="1"><v>46090.5</v></c>
                  <c r="B19" t="inlineStr"><is><t>转账</t></is></c>
                  <c r="C19" t="inlineStr"><is><t>李四</t></is></c>
                  <c r="E19" t="inlineStr"><is><t>收入</t></is></c>
                  <c r="F19"><v>200.00</v></c>
                  <c r="H19" t="inlineStr"><is><t>已存入零钱</t></is></c>
                  <c r="I19" t="inlineStr"><is><t>WX9002</t></is></c>
                </row>
                <row r="20">
                  <c r="A20" t="s"><v>10</v></c>
                  <c r="B20" t="s"><v>11</v></c>
                  <c r="C20" t="inlineStr"><is><t>失败测试</t></is></c>
                  <c r="E20" t="inlineStr"><is><t>支出</t></is></c>
                  <c r="F20"><v>10.00</v></c>
                  <c r="H20" t="inlineStr"><is><t>已撤销</t></is></c>
                </row>
              </sheetData>
            </worksheet>
        """.trimIndent()

        return ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                fun put(path: String, content: String) {
                    zos.putNextEntry(ZipEntry(path))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put("[Content_Types].xml", "<Types/>")
                put("xl/workbook.xml", workbookXml)
                put("xl/_rels/workbook.xml.rels", relsXml)
                put("xl/styles.xml", stylesXml)
                put("xl/sharedStrings.xml", sharedStringsXml)
                put("xl/worksheets/sheet1.xml", sheet1Xml)
            }
            baos.toByteArray()
        }
    }
}
