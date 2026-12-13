package com.jianji.ledger.ui

import android.os.Bundle
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jianji.ledger.R
import com.jianji.ledger.data.LedgerRepository
import com.jianji.ledger.databinding.ActivityCategoryManageBinding
import com.jianji.ledger.model.CategoryItem
import com.jianji.ledger.model.TransactionType

class CategoryManageActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCategoryManageBinding
    private lateinit var repo: LedgerRepository
    private lateinit var adapter: CatManageAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCategoryManageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        repo = LedgerRepository.getInstance(this)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnAddCategory.setOnClickListener { showAddDialog() }

        adapter = CatManageAdapter { item ->
            AlertDialog.Builder(this)
                .setTitle("删除分类「${item.name}」？")
                .setMessage("已有账单的分类名称不会受影响。")
                .setPositiveButton("删除") { _, _ ->
                    repo.deleteCategory(item.id)
                    loadList()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        binding.rvCategoryList.layoutManager = LinearLayoutManager(this)
        binding.rvCategoryList.adapter = adapter
        loadList()
    }

    private fun loadList() {
        adapter.submit(repo.getAllCategories())
    }

    private fun showAddDialog() {
        val input = EditText(this).apply {
            hint = "输入新分类名称（如 宠物）"
        }
        val types = arrayOf("支出", "收入", "其他")
        var selectedIdx = 0
        AlertDialog.Builder(this)
            .setTitle("新增分类")
            .setSingleChoiceItems(types, 0) { _, which -> selectedIdx = which }
            .setView(input)
            .setPositiveButton("添加") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    Toast.makeText(this, "分类名称不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val type = TransactionType.fromCode(selectedIdx)
                repo.addCategory(type, name, "custom", "#3B71F6")
                loadList()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private class CatManageAdapter(
        private val onDelete: (CategoryItem) -> Unit
    ) : RecyclerView.Adapter<CatManageAdapter.VH>() {

        private var items: List<CategoryItem> = emptyList()

        fun submit(list: List<CategoryItem>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                )
                setPadding(40, 28, 40, 28)
            }
            val title = TextView(parent.context).apply {
                textSize = 15f
                setTextColor(parent.context.getColor(R.color.text_primary))
            }
            val action = TextView(parent.context).apply {
                text = "删除"
                textSize = 13f
                setTextColor(parent.context.getColor(R.color.status_red))
            }
            row.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(action)
            return VH(row, title, action)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = "[${item.type.displayName}] ${item.name}"
            holder.action.setOnClickListener { onDelete(item) }
        }

        class VH(
            root: LinearLayout,
            val title: TextView,
            val action: TextView
        ) : RecyclerView.ViewHolder(root)
    }
}
