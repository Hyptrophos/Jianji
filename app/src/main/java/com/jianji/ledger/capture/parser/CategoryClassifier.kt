package com.jianji.ledger.capture.parser

import com.jianji.ledger.model.TransactionType

object CategoryClassifier {

    private val foodKeywords = listOf(
        "美团", "饿了么", "瑞幸", "星巴克", "霸王茶姬", "喜茶", "奈雪", "蜜雪冰城",
        "麦当劳", "肯德基", "汉堡王", "必胜客", "海底捞", "餐厅", "餐饮", "饭店",
        "面馆", "米粉", "烧烤", "奶茶", "咖啡", "早餐", "午餐", "晚餐", "小吃",
        "食堂", "便利店", "罗森", "全家", "7-11", "711", "烘焙", "面包", "火锅",
        "Luckin", "Starbucks", "McDonald", "KFC", "Coffee", "Cafe", "Heytea"
    )

    private val transportKeywords = listOf(
        "滴滴", "打车", "出租", "高德", "曹操", "花小猪", "地铁", "公交", "通卡",
        "12306", "铁路", "火车", "高铁", "航空", "机票", "航旅", "加油", "石化",
        "石油", "停车", "ETC", "充电桩", "哈啰", "青桔", "单车", "高速"
    )

    private val shoppingKeywords = listOf(
        "淘宝", "天猫", "京东", "拼多多", "唯品会", "得物", "小米", "Apple", "苹果",
        "超市", "沃尔玛", "永辉", "山姆", "盒马", "大润发", "物美", "屈臣氏",
        "优衣库", "迪卡侬", "服饰", "百货", "商城", "旗舰店", "小卖部"
    )

    private val entertainmentKeywords = listOf(
        "电影", "影院", "猫眼", "淘票票", "网易云", "QQ音乐", "腾讯视频", "爱奇艺",
        "优酷", "哔哩哔哩", "B站", "Steam", "游戏", "王者", "原神", "KTV",
        "剧本杀", "台球", "网吧", "会员", "VIP"
    )

    private val housingKeywords = listOf(
        "房租", "租金", "物业", "水费", "电费", "燃气", "煤气", "供暖", "宽带", "自如"
    )

    private val phoneKeywords = listOf(
        "移动", "联通", "电信", "话费", "流量", "充值", "中国广电"
    )

    private val medicalKeywords = listOf(
        "医院", "诊所", "药房", "大药房", "药店", "门诊", "挂号", "体检", "牙科", "眼科"
    )

    private val studyKeywords = listOf(
        "书店", "图书", "课程", "教育", "培训", "考试", "报名费", "学费", "文具", "得到"
    )

    private val travelKeywords = listOf(
        "携程", "去哪儿", "飞猪", "同程", "酒店", "民宿", "宾馆", "景区", "门票", "旅游"
    )

    private val internalExcludedKeywords = listOf(
        "信用卡还款", "还信用卡", "自转", "本人账户", "卡内互转", "零钱提现",
        "提现到银行卡", "余额宝转入", "转入零钱通", "零钱通转入", "基金申购",
        "理财申购", "定期存款", "自动还款"
    )

    private val genericGateways = setOf(
        "财付通", "微信支付", "微信", "Tenpay", "支付宝", "支付宝-消费",
        "网联", "银联", "快捷支付", "条码支付", "第三方支付", "网上支付"
    )

    fun classifyExpense(merchantOrText: String): String {
        val text = merchantOrText.trim()
        if (text.isEmpty()) return "消费"
        return when {
            foodKeywords.any { text.contains(it, ignoreCase = true) } -> "餐饮"
            transportKeywords.any { text.contains(it, ignoreCase = true) } -> "交通"
            shoppingKeywords.any { text.contains(it, ignoreCase = true) } -> "购物"
            entertainmentKeywords.any { text.contains(it, ignoreCase = true) } -> "娱乐"
            housingKeywords.any { text.contains(it, ignoreCase = true) } -> "住房"
            phoneKeywords.any { text.contains(it, ignoreCase = true) } -> "通讯"
            medicalKeywords.any { text.contains(it, ignoreCase = true) } -> "医疗"
            studyKeywords.any { text.contains(it, ignoreCase = true) } -> "学习"
            travelKeywords.any { text.contains(it, ignoreCase = true) } -> "旅行"
            text.contains("红包") || text.contains("red packet", ignoreCase = true) -> "红包"
            text.contains("转账") || text.contains("transfer", ignoreCase = true) ||
                text.contains("made a trans", ignoreCase = true) ||
                text.contains("awaiting ", ignoreCase = true) ||
                ((text.contains("waiting for ", ignoreCase = true)) &&
                    (text.contains("accept", ignoreCase = true) ||
                        text.contains("confirm", ignoreCase = true) ||
                        text.contains("receive", ignoreCase = true) ||
                        text.contains("receipt", ignoreCase = true) ||
                        text.contains("...") || text.contains("…"))) -> "转账"
            else -> "消费"
        }
    }

    fun classifyIncome(merchantOrText: String): String {
        val text = merchantOrText.trim()
        return when {
            text.contains("工资") || text.contains("薪资") || text.contains("代发") -> "工资"
            text.contains("奖金") || text.contains("绩效") -> "奖金"
            text.contains("退款") || text.contains("退回") || text.contains("撤回") -> "退款"
            text.contains("红包") || text.contains("red packet", ignoreCase = true) -> "红包"
            text.contains("转账") || text.contains("转入") || text.contains("transfer", ignoreCase = true) -> "转账"
            text.contains("分红") || text.contains("利息") || text.contains("收益") -> "理财"
            else -> "其他"
        }
    }

    fun isBudgetExcluded(type: TransactionType, text: String): Boolean {
        if (type == TransactionType.OTHER) return true
        return internalExcludedKeywords.any { text.contains(it, ignoreCase = true) }
    }

    fun isGenericGatewayMerchant(merchant: String): Boolean {
        val clean = merchant.trim()
        if (clean.isEmpty()) return true
        return genericGateways.any { clean.equals(it, ignoreCase = true) } ||
            clean.startsWith("财付通") ||
            clean.startsWith("支付宝（中国）")
    }

    fun mentionsThirdPartyGateway(text: String): Boolean {
        return text.contains("财付通") ||
            text.contains("微信") ||
            text.contains("Tenpay", ignoreCase = true) ||
            text.contains("支付宝") ||
            text.contains("Alipay", ignoreCase = true) ||
            text.contains("网联") ||
            text.contains("快捷支付") ||
            text.contains("条码支付")
    }
}
