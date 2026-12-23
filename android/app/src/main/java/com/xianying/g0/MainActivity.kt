package com.xianying.g0

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        layout.addView(
            TextView(this).apply {
                text = "Xianying G0 diagnostic lab"
                textSize = 22f
            }
        )
        listOf(
            "Model benchmark",
            "Query benchmark",
            "Photo render",
            "Mixed render",
            "Replace-shot benchmark",
            "Export evidence",
        ).forEach { label ->
            layout.addView(
                Button(this).apply {
                    text = label
                    isEnabled = false
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        setContentView(layout)
    }
}
